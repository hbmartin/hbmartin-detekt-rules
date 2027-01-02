package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSamConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtPropertyAccessor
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

// The call that takes a value and the parameter that the value is bound to.
private data class CallbackBinding(
    val site: KtCallExpression,
    val call: KaFunctionCall<*>,
    val parameter: KaValueParameterSymbol,
) {
    val callee: KaFunctionSymbol get() = call.symbol
}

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
    return if (resolved != null && parameter != null) CallbackBinding(site, resolved, parameter) else null
}

// Follow collection when a suspend helper visibly defers its callback into a cold Flow. Assume other
// suspend callbacks can run. A coroutine builder schedules its block in the scope it is called on.
private fun KaSession.runsInFlow(binding: CallbackBinding): Boolean {
    val callee = binding.callee
    val parameter = binding.parameter
    return when {
        matchesOrOverrides(callee, FLOW_COLLECT) -> true
        !isDeclaredAsFunction(binding) -> false
        callee.isSuspendFunction -> !defersCallbackIntoFlow(binding.call, parameter) || mayBeCollected(binding.site)
        callee.fqNameString in COROUTINE_BUILDERS -> true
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

internal val KaFunctionSymbol.isSuspendFunction: Boolean
    get() = (this as? KaNamedFunctionSymbol)?.isSuspend == true

private const val CALLBACK_FLOW = "$FLOW_PACKAGE.callbackFlow"
private const val FLOW_COLLECTOR = "$FLOW_PACKAGE.FlowCollector"
private val FLOW_COLLECT = setOf("$FLOW_PACKAGE.Flow.collect")
private val COROUTINE_BUILDERS = setOf("kotlinx.coroutines.async", "kotlinx.coroutines.launch")
