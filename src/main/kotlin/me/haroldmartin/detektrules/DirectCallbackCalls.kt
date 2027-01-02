package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaExplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents

// Check direct calls at the top level of the helper, including val result = block() followed by a return.
// A second reference could save or forward the callback to code that runs later.
internal fun KaSession.directlyInvokesParameter(
    call: KaFunctionCall<*>,
    parameter: KaValueParameterSymbol,
    requirement: CallbackRequirement,
): Boolean {
    val callee = call.symbol
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val source = declared?.psi as? KtNamedFunction
    val body = source?.bodyExpression ?: return false
    val callbackIndex = callee.valueParameters.indexOf(parameter)
    val original = declared.valueParameters.getOrNull(callbackIndex)
    val isConfinementRequired = requirement == CallbackRequirement.CONFINED
    return original != null && (requirement == CallbackRequirement.POSSIBLY_EAGER || hasFixedDispatch(call)) &&
        invokesOnlyDirectly(body, original, isConfinementRequired) &&
        (!isConfinementRequired || defaultsKeepCallbackConfined(call, declared, callbackIndex))
}

// Defaults run before the body, and each can read only the parameters declared before it. An override can rename the
// callback while inheriting a default from its base. A class can also take the body from one supertype and a default
// from another, so the supertypes of the function that the call resolves to count as well.
@OptIn(KaExperimentalApi::class)
private fun KaSession.defaultsKeepCallbackConfined(
    call: KaFunctionCall<*>,
    declared: KaNamedFunctionSymbol,
    callbackIndex: Int,
): Boolean {
    val callee = call.symbol
    val supplied = call.valueArgumentMapping.values.map { it.symbol }.toSet()
    val omitted = callee.valueParameters.withIndex().filter { (index, parameter) ->
        index > callbackIndex && parameter !in supplied && (!parameter.isVararg || parameter.hasDefaultValue)
    }
    if (omitted.isEmpty()) return true
    val declarations = (sequenceOf(declared) + declared.allOverriddenSymbols + callee.allOverriddenSymbols)
        .map { it.fakeOverrideOriginal }
        .filterIsInstance<KaNamedFunctionSymbol>()
        .distinct()
        .toList()
    return omitted.all { (index, _) ->
        val owners = declarations.filter { it.valueParameters.getOrNull(index)?.hasDeclaredDefaultValue == true }
        owners.isNotEmpty() && owners.all { defaultKeepsCallbackConfined(it, index, callbackIndex) }
    }
}

// Local initializers run with the default. A lambda, function or object can keep a call for later.
// Other uses of the callback, such as passing it to another function, can also let it escape.
private fun KaSession.defaultKeepsCallbackConfined(
    owner: KaNamedFunctionSymbol,
    defaultIndex: Int,
    callbackIndex: Int,
): Boolean {
    if (owner.origin != KaSymbolOrigin.SOURCE) return false
    val defaulted = owner.valueParameters[defaultIndex].psi as? KtParameter
    val default = defaulted?.defaultValue
    val callback = owner.valueParameters.getOrNull(callbackIndex)
    return default != null && callback != null && default.collectDescendantsOfType<KtNameReferenceExpression> {
        it.getReferencedName() == callback.name.asString() && namedVariable(it) == callback
    }.all { use ->
        use.parents.takeWhile { it != defaulted }.none { it is KtDeclarationWithBody || it is KtClassOrObject } &&
            isDirectCallOf(use, callback)
    }
}

// Default expressions accept direct calls to the same function or SAM operations as helper bodies.
private fun KaSession.isDirectCallOf(use: KtNameReferenceExpression, callback: KaValueParameterSymbol): Boolean {
    val written = generateSequence<KtExpression>(use) { it.parent as? KtParenthesizedExpression }.lastOrNull() ?: use
    val direct = (written.parent as? KtCallExpression)?.takeIf { it.calleeExpression == written }
    val qualified = (written.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == written }
    val expression = direct ?: qualified?.selectorExpression as? KtCallExpression
    val call = expression?.let { resolvedFunctionCall(it) } ?: return false
    val receiver = (call.dispatchReceiver as? KaExplicitReceiverValue)?.expression
    return receiver != null && KtPsiUtil.safeDeparenthesize(receiver) == use &&
        callsSuppliedOperation(call, callback, isConfinementRequired = true)
}

// A collection must stay unshared even if a virtual call could dispatch to another implementation. An enum class is
// final, but one of its entries can override a member that it leaves open.
internal fun KaSession.hasFixedDispatch(call: KaFunctionCall<*>): Boolean {
    val receiver = call.dispatchReceiver
    val written = (receiver as? KaExplicitReceiverValue)?.expression
    val construction = written?.valueCall()?.let { resolvedFunctionCall(it) }?.symbol
    val owner = receiver?.run { type.expandedSymbol }
    val isStaticallyBound = call.symbol.modality == KaSymbolModality.FINAL ||
        written is KtSuperExpression || construction is KaConstructorSymbol
    val hasKnownBody = isStaticallyBound || owner?.run {
        modality == KaSymbolModality.FINAL &&
            (classKind != KaClassKind.ENUM_CLASS || enumEntriesUseResolvedBody(this, written, call.symbol))
    } == true
    return hasKnownBody && !runsInDelegate(call)
}

// A named entry determines dispatch on its own. For any other enum receiver, every entry must use the same body.
private fun KaSession.enumEntriesUseResolvedBody(
    owner: KaClassSymbol,
    receiver: KtExpression?,
    callee: KaFunctionSymbol,
): Boolean {
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol ?: return false
    val selected = receiver?.let { (valueIdentity(it) as? ValueIdentity.Singleton)?.symbol as? KaEnumEntrySymbol }
    val entries = if (selected != null && selected.containingDeclaration == owner) {
        listOf(selected)
    } else {
        owner.staticDeclaredMemberScope.callables.filterIsInstance<KaEnumEntrySymbol>().toList()
    }
    return entries.isNotEmpty() && entries.all { enumEntryUsesResolvedBody(it, declared) }
}

// An entry with no source body inherits the enum's implementation. Otherwise look for the resolved declaration
// in the entry's effective scope, where an override with the same signature replaces it.
private fun KaSession.enumEntryUsesResolvedBody(entry: KaEnumEntrySymbol, declared: KaNamedFunctionSymbol): Boolean {
    val source = (entry.psi as? KtEnumEntry)?.takeIf { entry.origin == KaSymbolOrigin.SOURCE } ?: return false
    return source.body == null || entry.initializer?.run {
        memberScope.callables(declared.name).any { it.fakeOverrideOriginal == declared }
    } == true
}

// A member that a class delegates runs in the delegate, whatever the declaration it stands for does. A subclass
// inherits the delegation, and sees the member as a substituted copy when the delegating class has type arguments.
private fun KaSession.runsInDelegate(call: KaFunctionCall<*>): Boolean {
    val callee = call.symbol
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val receiver = call.dispatchReceiver?.type
    val owners = (sequenceOf(receiver) + receiver?.allSupertypes.orEmpty()).mapNotNull { it?.expandedSymbol }
    val isInherited = declared != null && owners.any { owner ->
        owner.delegatedMemberScope.callables(declared.name).any { it.fakeOverrideOriginal == declared }
    }
    return callee.origin == KaSymbolOrigin.DELEGATED || isInherited
}

private fun KaSession.invokesOnlyDirectly(
    body: KtExpression,
    parameter: KaValueParameterSymbol,
    isConfinementRequired: Boolean,
): Boolean {
    val statements = (body as? KtBlockExpression)?.statements ?: listOf(body)
    val names = body.collectDescendantsOfType<KtNameReferenceExpression> {
        it.getReferencedName() == parameter.name.asString() && namedVariable(it) == parameter
    }
    val use = names.singleOrNull() ?: return false
    return statements.any { statement ->
        val expression = when (statement) {
            is KtReturnExpression -> statement.returnedExpression
            is KtProperty -> statement.initializer
            else -> statement
        }
        val call = expression?.valueCall()?.let { resolvedFunctionCall(it) }
        val receiver = (call?.dispatchReceiver as? KaExplicitReceiverValue)?.expression
        receiver != null && KtPsiUtil.safeDeparenthesize(receiver) == use &&
            callsSuppliedOperation(call, parameter, isConfinementRequired)
    }
}

private fun KaSession.callsSuppliedOperation(
    call: KaFunctionCall<*>,
    parameter: KaValueParameterSymbol,
    isConfinementRequired: Boolean,
): Boolean {
    val called = call.symbol.fakeOverrideOriginal as? KaNamedFunctionSymbol ?: return false
    val classId = (called.containingDeclaration as? KaClassSymbol)?.classId
    val isFunctionInvoke = called.name.asString() == "invoke" && classId?.run {
        val name = shortClassName.asString()
        when (packageFqName.asString()) {
            "kotlin" -> name.startsWith("Function")
            "kotlin.coroutines" -> name.startsWith("SuspendFunction")
            else -> false
        }
    } == true
    val type = parameter.returnType.fullyExpandedType
    val isSamMethod = called.modality == KaSymbolModality.ABSTRACT && type.isFunctionalInterface &&
        abstractCallbackOf(type.expandedSymbol) == called
    val isCallbackOperation = !called.isExtension && (isFunctionInvoke || isSamMethod)
    // An inherited SAM default can save its receiver before the callback runs.
    return isCallbackOperation && (!isConfinementRequired || !call.omitsDefaultArgument())
}

private fun KaSession.abstractCallbackOf(owner: KaClassSymbol?): KaNamedFunctionSymbol? = owner?.run {
    memberScope.callables.filterIsInstance<KaNamedFunctionSymbol>()
        .singleOrNull { it.modality == KaSymbolModality.ABSTRACT }
        ?.fakeOverrideOriginal as? KaNamedFunctionSymbol
}
