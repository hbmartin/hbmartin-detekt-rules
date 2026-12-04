package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker

internal fun KtNameReferenceExpression.referencedVariable(bindingContext: BindingContext): VariableDescriptor? =
    bindingContext[BindingContext.REFERENCE_TARGET, this] as? VariableDescriptor

// Follow a single immutable initializer in this file. A custom getter or a mutable binding may return another value.
internal fun KtExpression.stableInitializer(bindingContext: BindingContext): KtExpression? {
    val reference = KtPsiUtil.deparenthesize(this) as? KtNameReferenceExpression
    val variable = reference?.referencedVariable(bindingContext)?.takeIf { !it.isVar }
    val source = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    val isStable = variable !is PropertyDescriptor || variable.modality == Modality.FINAL
    return source?.takeIf { isStable && it.containingFile == containingFile && it.getter == null }?.initializer
}

// A read of a constructor val can be tied to its argument when the receiver comes from that constructor.
internal fun KtNameReferenceExpression.constructorPropertySource(
    property: VariableDescriptor,
    bindingContext: BindingContext,
): KtExpression? {
    val origin = getQualifiedExpressionForSelector()?.run {
        receiverExpression.stableInitializer(bindingContext) ?: receiverExpression
    }
    val call = origin?.valueCall()?.getResolvedCall(bindingContext)
    val constructor = (call?.resultingDescriptor as? ClassConstructorDescriptor)?.takeIf { it.isPrimary }
        ?: return null
    val pairIndex = PAIR_PROPERTY_INDICES[property.original.fqNameSafe.asString()]
        ?.takeIf { constructor.containingDeclaration.fqNameSafe.asString() == "kotlin.Pair" }
    val parameterIndex = pairIndex
        ?: constructor.valueParameters.singleOrNull {
            bindingContext[BindingContext.VALUE_PARAMETER_AS_PROPERTY, it.original]?.original == property.original
        }?.index
    return parameterIndex?.takeUnless { property.isVar }?.let { index ->
        call.valueArgumentsByIndex?.getOrNull(index)?.arguments
            ?.singleOrNull()
            ?.getArgumentExpression()
    }
}

private val PAIR_PROPERTY_INDICES = mapOf("kotlin.Pair.first" to 0, "kotlin.Pair.second" to 1)

// Kotlin records the resulting smart-cast type, but not the PSI that established it. Require a dominating test or cast
// of the same immutable reference. A contract from another scope does not prove that a type reference here reports.
internal fun KtNameReferenceExpression.hasReportableSmartCast(
    bindingContext: BindingContext,
    reportableType: (KtTypeReference) -> KotlinType?,
): Boolean {
    val reference = getQualifiedExpressionForSelector() ?: this
    val cast = bindingContext[BindingContext.SMARTCAST, reference] ?: bindingContext[BindingContext.SMARTCAST, this]
    // K1 can infer a narrowed call receiver, such as an intersection, without recording a SMARTCAST on the expression.
    val narrowedType = cast?.defaultType ?: (reference.parent as? KtQualifiedExpression)
        ?.takeIf { it.receiverExpression == reference }
        ?.selectorExpression
        ?.getResolvedCall(bindingContext)
        ?.run { resultingDescriptor.declaredReceiverType }
        ?: return false
    return reference.smartCastTypeReferences(bindingContext).mapNotNull(reportableType)
        .any { KotlinTypeChecker.DEFAULT.isSubtypeOf(narrowedType, it) }
}

private fun KtExpression.smartCastTypeReferences(bindingContext: BindingContext): Sequence<KtTypeReference> =
    parents.flatMap { parent ->
        when (parent) {
            is KtIfExpression -> sequenceOf(ifTypeReference(parent, bindingContext)).filterNotNull()
            is KtWhenEntry -> sequenceOf(whenTypeReference(parent, bindingContext)).filterNotNull()
            is KtBlockExpression -> precedingCastTypeReferences(parent, bindingContext)
            else -> emptySequence()
        }
    }

private fun KtExpression.ifTypeReference(parent: KtIfExpression, bindingContext: BindingContext): KtTypeReference? {
    val condition = KtPsiUtil.deparenthesize(parent.condition) as? KtIsExpression ?: return null
    val matchedBranch = if (condition.isNegated) parent.`else` else parent.then
    return condition.typeReference.takeIf {
        matchedBranch?.isAncestor(this, strict = false) == true && sameReference(condition.leftHandSide, bindingContext)
    }
}

private fun KtExpression.whenTypeReference(entry: KtWhenEntry, bindingContext: BindingContext): KtTypeReference? {
    val condition = entry.conditions.singleOrNull() as? KtWhenConditionIsPattern
    val subject = (entry.parent as? KtWhenExpression)?.subjectExpression
    return condition?.typeReference.takeIf {
        condition?.isNegated == false && entry.expression?.isAncestor(this, strict = false) == true &&
            sameReference(subject, bindingContext)
    }
}

private fun KtExpression.precedingCastTypeReferences(
    block: KtBlockExpression,
    bindingContext: BindingContext,
): Sequence<KtTypeReference> = block.statements.asSequence()
    .takeWhile { !it.isAncestor(this, strict = false) }
    .mapNotNull { KtPsiUtil.deparenthesize(it) as? KtBinaryExpressionWithTypeRHS }
    .filter { it.operationReference.getReferencedNameElementType() == KtTokens.AS_KEYWORD }
    .filter { sameReference(it.left, bindingContext) }
    .mapNotNull { it.right }

private fun KtExpression.sameReference(other: KtExpression?, bindingContext: BindingContext): Boolean {
    val path = stableReferencePath(bindingContext)
    return path != null && path == other?.stableReferencePath(bindingContext)
}

// Include the receiver path so a test of one instance's property cannot cover a use on a different instance.
private fun KtExpression.stableReferencePath(bindingContext: BindingContext): List<DeclarationDescriptor>? {
    val expression = KtPsiUtil.deparenthesize(this)
    val qualified = expression as? KtQualifiedExpression
    val selector = (qualified?.selectorExpression ?: expression) as? KtNameReferenceExpression
    val variable = selector?.referencedVariable(bindingContext)?.takeUnless { it.isVar } ?: return null
    val implicit = selector.getResolvedCall(bindingContext)?.run {
        (extensionReceiver ?: dispatchReceiver) as? ImplicitReceiver
    }
    return if (qualified != null) {
        qualified.receiverExpression.stableReferencePath(bindingContext)?.plus(variable.original)
    } else {
        listOfNotNull(implicit?.declarationDescriptor, variable.original)
    }
}
