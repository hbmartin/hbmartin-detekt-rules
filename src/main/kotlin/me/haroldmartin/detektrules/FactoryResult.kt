package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

internal data class FactoryResult(val results: List<KtExpression>, val supplier: KtFunction? = null)

internal fun KtExpression.functionValueDeclaration(): KtFunction? = when (val value = KtPsiUtil.deparenthesize(this)) {
    is KtLambdaExpression -> value.functionLiteral
    is KtNamedFunction -> value.takeIf { it.name == null }
    else -> null
}

internal fun ResolvedCall<*>.callbackFactoryResult(bindingContext: BindingContext): FactoryResult? {
    val source = calledFunction()?.takeIf { it.containingFile == call.callElement.containingFile }
    val body = source?.bodyExpression
    val statement = (body as? KtBlockExpression)?.run { statements.singleOrNull() as? KtReturnExpression }
    val returned = if (source?.hasBlockBody() == true) statement?.returnedExpression else body
    val value = KtPsiUtil.deparenthesize(returned)
    val supplier = value?.run { valueCall()?.getResolvedCall(bindingContext)?.functionValue() }
    val reference = (supplier ?: value) as? KtNameReferenceExpression
    val parameter = reference?.referencedVariable(bindingContext) as? ValueParameterDescriptor
    val argument = parameter?.takeIf { it.containingDeclaration.original == resultingDescriptor.original }
        ?.let { argumentAt(it.index) }
    return when {
        argument == null -> null
        supplier == null -> FactoryResult(listOf(argument))
        else -> argument.stableOrigin(bindingContext).functionValueDeclaration()?.let { function ->
            val values = function.resultExpressions(bindingContext).flatMap { result ->
                if (result is KtBlockExpression) result.resultParts() else listOf(result)
            }
            FactoryResult(values, function).takeIf { values.isNotEmpty() }
        }
    }
}
