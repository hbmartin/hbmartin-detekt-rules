package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSamConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.psiUtil.parents

// A named class, method or accessor is a separate body. Object literals run their initializers when created.
internal fun KaSession.isInCallbackFlow(call: KtCallExpression): Boolean {
    val callbacks = call.parents.takeWhile { !it.isDeferredDeclaration() }.filter {
        it is KtLambdaExpression || it is KtNamedFunction
    }.filterIsInstance<KtExpression>()
    for (callback in callbacks) {
        val binding = callbackBinding(callback)
        if (binding?.run { callee.fqNameString } == CALLBACK_FLOW) return true
        val isExecuted = binding != null && runsInFlow(binding)
        if (!isExecuted && !isCalledInPlace(callback)) break
    }
    return false
}

private fun PsiElement.isDeferredDeclaration(): Boolean = when (this) {
    is KtNamedFunction -> name != null
    is KtPropertyAccessor -> true
    is KtClassOrObject -> (this as? KtObjectDeclaration)?.isObjectLiteral() != true
    else -> false
}

// The call that takes a value, the function that it resolves to, and the parameter that the value is bound to.
private data class CallbackBinding(
    val site: KtCallExpression,
    val callee: KaFunctionSymbol,
    val parameter: KaValueParameterSymbol,
)

// `FlowCollector { }` wraps its lambda in a collector. What runs the lambda is the `collect` that takes the collector.
private fun KaSession.callbackBinding(callback: KtExpression): CallbackBinding? {
    val direct = bindingOf(callback)
    val constructor = direct?.callee as? KaSamConstructorSymbol
    return if (direct != null && constructor?.run { returnType.fqNameString } == FLOW_COLLECTOR) {
        bindingOf(direct.site)?.takeIf { matchesOrOverrides(it.callee, FLOW_COLLECT) }
    } else {
        direct
    }
}

// A callback that a branch of an `if`, a `when` or an elvis selects is bound where the whole expression is passed.
private fun KaSession.bindingOf(value: KtExpression): CallbackBinding? {
    val (site, argument) = value.outermostResult.argumentCall() ?: return null
    val resolved = resolvedFunctionCall(site)
    val parameter = resolved?.valueArgumentMapping?.get(argument.getArgumentExpression())?.symbol
    return if (resolved != null && parameter != null) CallbackBinding(site, resolved.symbol, parameter) else null
}

// A suspend function runs a callback before it returns, and a coroutine builder runs its block in the scope it is
// called on. A Flow operator or builder runs its callbacks when the Flow that it returns is collected.
private fun KaSession.runsInFlow(binding: CallbackBinding): Boolean {
    val callee = binding.callee
    return when {
        matchesOrOverrides(callee, FLOW_COLLECT) -> true
        !isDeclaredAsFunction(binding) -> false
        callee.isSuspendFunction || callee.fqNameString in COROUTINE_BUILDERS -> true
        else -> returnsFlow(callee) && mayBeCollected(binding.site)
    }
}

// Judges the parameter by the type that the function declares for it. `send(element: E)` takes a lambda as a value
// to pass on, although `E` is a function type in a call on a `SendChannel<() -> Unit>`.
private fun KaSession.isDeclaredAsFunction(binding: CallbackBinding): Boolean {
    val index = binding.callee.valueParameters.indexOf(binding.parameter)
    val original = binding.callee.fakeOverrideOriginal as? KaFunctionSymbol
    val declared = original?.run { valueParameters.getOrNull(index) } ?: binding.parameter
    return declared.returnType.fullyExpandedType is KaFunctionType
}

// Nothing collects a Flow whose value is dropped: one that is a statement of its own, or one held in a local `val`
// that is not used. An operator only wraps the Flow that it is given, so what becomes of its own result decides.
// Any other use may collect the Flow: a terminal operator such as `first()`, `launchIn`, or a function that is not
// known here. Each `val` is followed once, so that Flows which are merged again and again do not multiply the paths.
private fun KaSession.mayBeCollected(flow: KtExpression): Boolean {
    @Suppress("AvoidMutableCollections")
    val followed = mutableSetOf<KtProperty>()

    fun isUsed(expression: KtExpression, steps: Int): Boolean {
        val value = expression.wholeResult
        val consumer = value.consumingCall()
        val variable = (value.parent as? KtProperty)?.takeIf { it.isLocal && !it.isVar && it.initializer == value }
        return when {
            steps == 0 -> true
            consumer != null -> !wrapsFlow(consumer) || isUsed(consumer, steps - 1)
            variable != null -> followed.add(variable) && usesOf(variable).any { isUsed(it, steps - 1) }
            else -> value.isUsedAsExpression
        }
    }
    return isUsed(flow, MAX_FLOW_STEPS)
}

// A `try` has the result of its block or of a `catch`, but not that of its `finally`.
private val KtExpression.wholeResult: KtExpression
    get() = generateSequence(outermostResult) { it.enclosingTry()?.outermostResult }.lastOrNull() ?: this

private fun KtExpression.enclosingTry(): KtTryExpression? = when (val enclosing = parent) {
    is KtTryExpression -> enclosing.takeIf { it.tryBlock == this }
    is KtCatchClause -> (enclosing.parent as? KtTryExpression)?.takeIf { enclosing.catchBody == this }
    else -> null
}

// The call that takes a value as its receiver or as one of its arguments.
private fun KtExpression.consumingCall(): KtCallExpression? {
    val qualified = (parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == this }
    return qualified?.selectorExpression as? KtCallExpression ?: argumentCall()?.first
}

// `stateIn` and `shareIn` return a Flow as well, but they start to collect the one they are called on.
private fun KaSession.wrapsFlow(call: KtCallExpression): Boolean {
    val callee = resolvedFunction(call)?.takeIf { !it.isSuspendFunction && it.fqNameString !in SHARING_OPERATORS }
    return callee != null && returnsFlow(callee)
}

private fun KaSession.returnsFlow(callee: KaFunctionSymbol): Boolean =
    callee.isInPackage(FLOW_PACKAGES) && isOrExtendsAnyOf(callee.returnType, FLOW)

private val KaFunctionSymbol.isSuspendFunction: Boolean
    get() = (this as? KaNamedFunctionSymbol)?.isSuspend == true

private const val MAX_FLOW_STEPS = 64
private const val FLOW_PACKAGE = "kotlinx.coroutines.flow"
private const val CALLBACK_FLOW = "$FLOW_PACKAGE.callbackFlow"
private const val FLOW_COLLECTOR = "$FLOW_PACKAGE.FlowCollector"
private val FLOW_PACKAGES = setOf(FLOW_PACKAGE)
private val FLOW = setOf("$FLOW_PACKAGE.Flow")
private val FLOW_COLLECT = setOf("$FLOW_PACKAGE.Flow.collect")
private val SHARING_OPERATORS = setOf("$FLOW_PACKAGE.shareIn", "$FLOW_PACKAGE.stateIn")
private val COROUTINE_BUILDERS = setOf("kotlinx.coroutines.async", "kotlinx.coroutines.launch")
