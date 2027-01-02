package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtInstanceExpressionWithLabel
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.resolution.KtResolvableCall

// Checks each default that the call leaves to the function, in the declaration that writes it. An override inherits
// its defaults. A class can also take the body from one supertype and a default from another, so the supertypes of
// the function that the call resolves to count as well. A default that no declaration in sight writes fails.
@OptIn(KaExperimentalApi::class)
internal fun KaSession.everyOmittedDefault(
    call: KaFunctionCall<*>,
    declared: KaNamedFunctionSymbol,
    from: Int,
    passes: (owner: KaNamedFunctionSymbol, index: Int) -> Boolean,
): Boolean {
    val callee = call.symbol
    val supplied = call.valueArgumentMapping.values.map { it.symbol }.toSet()
    val omitted = callee.valueParameters.withIndex().filter { (index, parameter) ->
        index >= from && parameter !in supplied && (!parameter.isVararg || parameter.hasDefaultValue)
    }
    if (omitted.isEmpty()) return true
    val declarations = (sequenceOf(declared) + declared.allOverriddenSymbols + callee.allOverriddenSymbols)
        .map { it.fakeOverrideOriginal }
        .filterIsInstance<KaNamedFunctionSymbol>()
        .distinct()
        .toList()
    return omitted.all { (index, _) ->
        val owners = declarations.filter { it.valueParameters.getOrNull(index)?.hasDeclaredDefaultValue == true }
        owners.isNotEmpty() && owners.all { passes(it, index) }
    }
}

// A default that a SAM method inherits runs with the callback as `this`, before the callback itself. It can save the
// callback as `this` or through `super`, and through a member, an extension or a context parameter that takes `this`
// unnamed. The receiver of a lambda or an object that the default writes is another value, whether it is named,
// implied or reached through `super`, and so is a named object such as a companion.
internal fun KaSession.defaultIgnoresReceiver(owner: KaNamedFunctionSymbol, index: Int): Boolean {
    val written = (owner.valueParameters[index].psi as? KtParameter)?.defaultValue
    val default = written?.takeIf { owner.origin == KaSymbolOrigin.SOURCE } ?: return false
    val named = default.collectDescendantsOfType<KtInstanceExpressionWithLabel>().map { instanceOwner(it) }
    val implicit = default.collectDescendantsOfType<KtResolvableCall>().flatMap { implicitOwnersOf(it) }
    return (named + implicit).all { receiver ->
        (receiver as? KaClassSymbol)?.run { classKind.isObject } == true ||
            receiver?.psi?.let { default.isAncestor(it) } == true
    }
}

// The declaration whose receiver `this` or `super` stands for. A `super` with no label belongs to the class that it
// is written in, and one with a label is left unknown.
private fun KaSession.instanceOwner(instance: KtInstanceExpressionWithLabel): KaSymbol? =
    if (instance is KtThisExpression) {
        thisReceiverOwner(instance)
    } else {
        instance.takeIf { it.getTargetLabel() == null }?.getStrictParentOfType<KtClassOrObject>()?.classSymbol
    }
