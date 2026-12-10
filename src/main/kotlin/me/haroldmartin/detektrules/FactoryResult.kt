package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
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
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.types.typeUtil.isSubtypeOf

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
        argument == null -> {
            null
        }
        supplier == null -> {
            FactoryResult(listOf(argument))
        }
        else -> {
            argument.stableOrigin(bindingContext).functionValueDeclaration()?.supplierResult(bindingContext)
        }
    }
}

// The callback arguments a call with an unknown body could hand back: one whose own type fits the call's result, or a
// function literal whose result type does. A predicate, such as the one `first { ... }` takes, is neither.
internal fun ResolvedCall<*>.argumentResults(bindingContext: BindingContext): List<FactoryResult> {
    val result = resultingDescriptor.returnType ?: return emptyList()
    return callbackArguments(bindingContext).mapNotNull { argument ->
        val type = argument.getType(bindingContext)
        val produced = type?.takeIf { it.isBuiltinFunctionalType }?.getReturnTypeFromFunctionType()
        val function = argument.stableOrigin(bindingContext).functionValueDeclaration()
        when {
            type != null && type.isSubtypeOf(result) -> {
                FactoryResult(listOf(argument))
            }
            function != null && produced != null && produced.isSubtypeOf(result) -> {
                function.supplierResult(bindingContext)
            }
            else -> {
                null
            }
        }
    }
}

// The values a supplier literal produces, looking through the block a branch of its result is written as.
private fun KtFunction.supplierResult(bindingContext: BindingContext): FactoryResult? {
    val values = resultExpressions(bindingContext).flatMap { result ->
        if (result is KtBlockExpression) result.resultParts() else listOf(result)
    }
    return FactoryResult(values, this).takeIf { values.isNotEmpty() }
}
