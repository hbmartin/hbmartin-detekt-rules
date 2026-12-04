package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe

// Map an inferred iteration parameter to the elements of a known read-only factory in this file.
internal fun KtExpression.iterationElements(bindingContext: BindingContext): List<KtExpression>? {
    val call = iterationInput(bindingContext)?.run { stableOrigin(bindingContext).valueCall() } ?: return null
    val name = call.resolvedDescriptor(bindingContext)?.run { original.fqNameSafe.asString() }
    val arguments = call.valueArguments
    return arguments.takeIf { name in ELEMENT_FACTORIES && it.all { argument -> argument.getSpreadElement() == null } }
        ?.mapNotNull { it.getArgumentExpression() }
}

// The collection a `for` loop or a `map`/`forEach` lambda takes this parameter's elements from.
internal fun KtExpression.iterationInput(bindingContext: BindingContext): KtExpression? {
    val variable = (KtPsiUtil.deparenthesize(this) as? KtNameReferenceExpression)?.referencedVariable(bindingContext)
    val declaration = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtParameter
    return declaration?.loopInput(bindingContext)
        ?: (variable as? ValueParameterDescriptor)?.lambdaInput(bindingContext)
}

private fun KtParameter.loopInput(bindingContext: BindingContext): KtExpression? {
    val loop = getStrictParentOfType<KtForExpression>()?.takeIf { it.loopParameter == this }
    val range = loop?.loopRange
    val iterator = range?.let { bindingContext[BindingContext.LOOP_RANGE_ITERATOR_RESOLVED_CALL, it] }
    val next = range?.let { bindingContext[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, it] }
    return range.takeIf {
        iterator?.run { resultingDescriptor.isStandardCollectionIterator() } == true &&
            next?.run { resultingDescriptor.matchesOrOverrides(ITERATOR_NEXT) } == true
    }
}

private fun CallableDescriptor.isStandardCollectionIterator(): Boolean = matchesOrOverrides(ITERATORS) ||
    original.fqNameSafe.asString() == "kotlin.collections.iterator" &&
    original.extensionReceiverParameter?.run { type.fqNameString in MAP_CLASSES } == true

private fun ValueParameterDescriptor.lambdaInput(bindingContext: BindingContext): KtExpression? {
    val literal = DescriptorToSourceUtils.descriptorToDeclaration(containingDeclaration) as? KtFunctionLiteral
    val lambda = literal?.parent as? KtLambdaExpression
    val (call, _) = lambda?.argumentCall() ?: return null
    val name = call.getResolvedCall(bindingContext)?.run { resultingDescriptor.original.fqNameSafe.asString() }
    return call.getQualifiedExpressionForSelector()?.takeIf { index == 0 && name in ELEMENT_ITERATORS }
        ?.receiverExpression
}

private val ELEMENT_FACTORIES = setOf(
    "kotlin.collections.listOf",
    "kotlin.collections.setOf",
    "kotlin.sequences.sequenceOf",
)

private val ELEMENT_ITERATORS = setOf(
    "kotlin.collections.map",
    "kotlin.collections.forEach",
    "kotlin.sequences.map",
    "kotlin.sequences.forEach",
)

private val ITERATORS = setOf("kotlin.collections.Iterable.iterator", "kotlin.sequences.Sequence.iterator")

private val ITERATOR_NEXT = setOf("kotlin.collections.Iterator.next")
