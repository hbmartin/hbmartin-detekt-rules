package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

// The collection whose elements this name reads: a `for` loop variable, or the element parameter of the lambda that a
// per-element call such as `forEach` runs.
internal fun KtNameReferenceExpression.iteratedCollection(context: BindingContext): KtExpression? {
    val variable = referencedVariable(context) ?: return null
    val parameter = DescriptorToSourceUtils.descriptorToDeclaration(variable) as? KtParameter
    val loop = (parameter?.parent as? KtForExpression)?.takeIf { it.loopParameter == parameter }
    return loop?.loopRange ?: (variable as? ValueParameterDescriptor)?.elementSource(context)
}

// The receiver of a per-element call, when this is the last parameter of the lambda it runs for each element.
private fun ValueParameterDescriptor.elementSource(context: BindingContext): KtExpression? {
    val function = containingDeclaration as? FunctionDescriptor
    val literal = function?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtFunctionLiteral
    val call = (literal?.parent as? KtLambdaExpression)?.argumentCall()?.run { first.getResolvedCall(context) }
    val isElement = call?.callbackName in ELEMENT_ITERATIONS && index == function?.run { valueParameters.lastIndex }
    return call?.expressionReceiver?.takeIf { isElement }
}

private val ELEMENT_ITERATIONS = listOf("forEach", "forEachIndexed", "onEach", "onEachIndexed")
    .flatMap { listOf("kotlin.collections.$it", "kotlin.sequences.$it") }
    .toSet()
