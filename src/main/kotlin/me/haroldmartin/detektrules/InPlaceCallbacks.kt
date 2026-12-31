package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.contracts.description.KaContractCallsInPlaceContractEffectDeclaration
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

// A branch of an `if`, a `when`, or an elvis is judged as the whole. Ordinary inline function parameters cannot
// escape, but a crossinline callback can be saved for later even by a function that returns a number.
internal fun KaSession.isCalledInPlace(expression: KtExpression): Boolean {
    val outer = expression.outermostResult
    val (call, argument) = outer.argumentCall() ?: return isCalledWhereWritten(outer)
    val resolved = resolvedFunctionCall(call)
    val parameter = resolved?.valueArgumentMapping?.get(argument.getArgumentExpression())?.symbol
    return resolved != null && parameter != null && runsInCall(resolved.symbol, parameter)
}

private fun KaSession.runsInCall(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol): Boolean {
    val isInline = (callee as? KaNamedFunctionSymbol)?.isInline == true && !parameter.isNoinline &&
        !parameter.isCrossinline && parameter.returnType.fullyExpandedType is KaFunctionType
    return isInline || callsInPlace(callee, parameter) || runsAtOnce(callee, parameter) ||
        directlyInvokesParameter(callee, parameter)
}

// Use the original parameter position so overrides of Java removeIf can name their parameter differently.
private fun KaSession.runsAtOnce(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol): Boolean {
    val index = callee.valueParameters.indexOf(parameter)
    val declarations = sequenceOf(callee) + callee.allOverriddenSymbols.filterIsInstance<KaFunctionSymbol>()
    return declarations.mapNotNull { it.fakeOverrideOriginal as? KaFunctionSymbol }.any { declared ->
        val name = declared.valueParameters.getOrNull(index)?.run { name.asString() }
        val isArrayInitializer = name == "init" && declared is KaConstructorSymbol &&
            declared.returnType.fqNameString in ARRAY_FQ_NAMES
        isArrayInitializer || name in EAGER_PARAMETERS[declared.fqNameString].orEmpty()
    }
}

// A statically dispatched helper with a single direct call, as in `fun <F : () -> Int> run(block: F) = block()`.
private fun KaSession.directlyInvokesParameter(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol): Boolean {
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val function = declared?.run { if (modality == KaSymbolModality.FINAL) psi as? KtNamedFunction else null }
    val body = function?.bodyExpression
    val result = if (body is KtBlockExpression) {
        (body.statements.singleOrNull() as? KtReturnExpression)?.returnedExpression
    } else {
        body
    }
    val expression = result?.let(KtPsiUtil::safeDeparenthesize)
    val qualified = expression as? KtQualifiedExpression
    val call = (qualified?.selectorExpression ?: expression) as? KtCallExpression ?: return false
    val target = qualified?.receiverExpression ?: call.calleeExpression
    val receiver = target?.let(KtPsiUtil::safeDeparenthesize) as? KtNameReferenceExpression
    val sourceParameter = declared?.run { valueParameters.getOrNull(callee.valueParameters.indexOf(parameter)) }
    return receiver != null && sourceParameter != null && namedVariable(receiver) == sourceParameter &&
        isMemberInvoke(call) && call.valueArguments.all { argument ->
            argument.collectDescendantsOfType<KtNameReferenceExpression> { namedVariable(it) == sourceParameter }
                .isEmpty()
        }
}

// `contract { callsInPlace(block) }` promises that the function calls `block` before it returns and never after. A
// class that inherits the function from a generic class has parameters of its own for it, as `StringRunner` has for
// `fun <R> execute(block: (X) -> R)` of `Runner<X>`. The contract names the parameter of the declaration, so that
// one is looked up by its position.
@OptIn(KaExperimentalApi::class)
private fun KaSession.callsInPlace(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol): Boolean {
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val named = declared?.run { valueParameters.getOrNull(callee.valueParameters.indexOf(parameter)) }
    val effects = declared?.contractEffects.orEmpty()
        .filterIsInstance<KaContractCallsInPlaceContractEffectDeclaration>()
    return named != null && effects.any { it.valueParameterReference.symbol == named }
}

// `{ query }()`, `(::Shown)()`, or `(::Shown).invoke()`. An extension named `invoke` need not call its receiver,
// however the call is written.
private fun KaSession.isCalledWhereWritten(function: KtExpression): Boolean {
    val direct = (function.parent as? KtCallExpression)?.takeIf { it.calleeExpression == function }
    val qualified = (function.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == function }
    val call = direct ?: qualified?.selectorExpression as? KtCallExpression
    return call != null && isMemberInvoke(call)
}

private fun KaSession.isMemberInvoke(call: KtCallExpression): Boolean {
    val called = resolvedFunctionCall(call)?.symbol as? KaNamedFunctionSymbol
    return called?.run { name.asString() == INVOKE && !isExtension } == true
}

// The largest expression that has this one as its value: around parentheses and the like, and around the `if`, the
// `when`, or the elvis that this one is a branch of.
internal val KtExpression.outermostResult: KtExpression
    get() = generateSequence(this) { it.outerValueWrapper() ?: it.enclosingBranching() }.lastOrNull() ?: this

private fun KtExpression.enclosingBranching(): KtExpression? = when (val enclosing = parent) {
    is KtContainerNode -> (enclosing.parent as? KtIfExpression)?.takeIf { it.then == this || it.`else` == this }
    is KtWhenEntry -> enclosing.parent as? KtWhenExpression
    is KtBlockExpression -> enclosing.takeIf { it.statements.lastOrNull() == this }
    is KtBinaryExpression -> enclosing.takeIf { it.operationToken == KtTokens.ELVIS }
    else -> null
}

private const val INVOKE = "invoke"

internal val ARRAY_FQ_NAMES = setOf(
    "kotlin.Array",
    "kotlin.BooleanArray",
    "kotlin.ByteArray",
    "kotlin.CharArray",
    "kotlin.DoubleArray",
    "kotlin.FloatArray",
    "kotlin.IntArray",
    "kotlin.LongArray",
    "kotlin.ShortArray",
    "kotlin.UByteArray",
    "kotlin.UIntArray",
    "kotlin.ULongArray",
    "kotlin.UShortArray",
)

// The callback positions that standard library functions consume before returning. Sequence.sortedWith is lazy.
private val EAGER_PARAMETERS = buildMap {
    val filter = setOf("filter")
    val predicate = setOf("predicate")
    val comparator = setOf("comparator")
    val selector = setOf("selector")
    put("java.util.Collection.removeIf", filter)
    put("kotlin.collections.MutableCollection.removeIf", filter + predicate)
    put("kotlin.collections.removeAll", predicate)
    put("kotlin.collections.retainAll", predicate)
    put("kotlin.collections.sortWith", comparator)
    put("kotlin.collections.sortedWith", comparator)
    for (name in listOf("sortBy", "sortByDescending", "sortedBy", "sortedByDescending")) {
        put("kotlin.collections.$name", selector)
    }
    for (packageName in listOf("kotlin.collections", "kotlin.sequences", "kotlin.text")) {
        put("$packageName.joinToString", setOf("transform"))
        for (name in listOf("maxWith", "maxWithOrNull", "minWith", "minWithOrNull")) {
            put("$packageName.$name", comparator)
        }
        for (name in listOf("maxOfWith", "maxOfWithOrNull", "minOfWith", "minOfWithOrNull")) {
            put("$packageName.$name", comparator + selector)
        }
    }
}
