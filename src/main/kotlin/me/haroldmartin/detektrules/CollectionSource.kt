package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.bindingContextUtil.getAbbreviatedTypeOrType
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.TypeUtils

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

// The expression a stable val's value was made by, following val aliases a bounded number of steps, since explicitly
// typed vals can refer to each other.
internal fun KtExpression.stableOrigin(bindingContext: BindingContext): KtExpression =
    generateSequence(this) { it.stableInitializer(bindingContext) }.take(MAX_ALIAS_STEPS).lastOrNull() ?: this

internal const val MAX_ALIAS_STEPS = 8

// A generic property read, e.g. `box.value` in `class Box<T>(val value: T)`, is covered by the type argument its
// receiver declares or by the reported constructor or `to` argument that set it.
internal fun KtNameReferenceExpression.isCoveredGenericRead(
    property: VariableDescriptor,
    flow: MutableValueFlow,
    reportableType: (KtTypeReference) -> KotlinType?,
    isReportedOrigin: (KtExpression) -> Boolean,
): Boolean {
    val bindingContext = flow.bindingContext
    val receiver = getQualifiedExpressionForSelector()?.receiverExpression ?: return false
    return declaredTypeArgument(property, bindingContext)?.let { reportableType(it) != null } == true ||
        receiver.constructorPropertySource(property, bindingContext)?.let(isReportedOrigin) == true ||
        receiver.iterationElements(bindingContext)?.let { elements ->
            elements.isNotEmpty() && elements.all { element ->
                val origin = element.constructorPropertySource(property, bindingContext)
                origin != null && isReportedOrigin(origin)
            }
        } == true
}

// A read of a constructor val can be tied to the argument that set it when the receiver comes from that constructor,
// directly or through stable vals, or from the `to` call that made a `Pair`.
private fun KtExpression.constructorPropertySource(
    property: VariableDescriptor,
    bindingContext: BindingContext,
): KtExpression? {
    val origin = KtPsiUtil.deparenthesize(stableOrigin(bindingContext))
    val owner = property.containingDeclaration as? ClassDescriptor
    val index = property.constructorParameterIndex(owner, bindingContext) ?: return null
    val constructorCall = origin?.valueCall()?.getResolvedCall(bindingContext)?.takeIf { call ->
        val constructor = call.resultingDescriptor as? ClassConstructorDescriptor
        constructor?.isPrimary == true && constructor.constructedClass.original == owner?.original
    }
    val pairIndex = PAIR_PROPERTY_INDICES[property.original.fqNameSafe.asString()]
    return pairIndex?.let { origin?.pairOperands(bindingContext)?.getOrNull(it) }
        ?: constructorCall?.valueArgumentsByIndex
            ?.getOrNull(index)
            ?.arguments
            ?.singleOrNull()
            ?.getArgumentExpression()
}

private val PAIR_PROPERTY_INDICES = mapOf("kotlin.Pair.first" to 0, "kotlin.Pair.second" to 1)

// The primary constructor parameter that declares this val. A class from a library does not record which parameter
// declares a property, but every primary constructor parameter of a data class, such as `Pair`, is a same-named val.
private fun VariableDescriptor.constructorParameterIndex(
    owner: ClassDescriptor?,
    bindingContext: BindingContext,
): Int? {
    val isConstructorVal = !isVar && (this as? PropertyDescriptor)?.extensionReceiverParameter == null
    val parameters = owner?.unsubstitutedPrimaryConstructor?.valueParameters.orEmpty()
    val parameter = parameters.singleOrNull {
        bindingContext[BindingContext.VALUE_PARAMETER_AS_PROPERTY, it]?.original == original
    } ?: parameters.singleOrNull { owner?.isData == true && it.name == name }
    return parameter?.index.takeIf { isConstructorVal }
}

// The type argument the receiver's declared type gives a generic property, e.g. `MutableList<Int>` for `box.value`
// when `box: Box<MutableList<Int>>`.
private fun KtNameReferenceExpression.declaredTypeArgument(
    property: VariableDescriptor,
    bindingContext: BindingContext,
): KtTypeReference? {
    val parameter = property.original.returnType?.let(TypeUtils::getTypeParameterDescriptorOrNull)
    val declaration = receiverVariable(bindingContext)?.let(DescriptorToSourceUtils::descriptorToDeclaration)
    val typeReference = (declaration as? KtCallableDeclaration)?.typeReference
    val element = typeReference?.typeElement
    val userType = ((element as? KtNullableType)?.innerType ?: element) as? KtUserType
    val owner = typeReference?.getAbbreviatedTypeOrType(bindingContext)?.run { constructor.declarationDescriptor }
    return parameter?.takeIf { owner != null && owner.original == it.containingDeclaration.original }
        ?.let { userType?.typeArguments?.getOrNull(it.index)?.typeReference }
}

private fun KtNameReferenceExpression.receiverVariable(bindingContext: BindingContext): VariableDescriptor? {
    val receiver = getQualifiedExpressionForSelector()?.run { KtPsiUtil.deparenthesize(receiverExpression) }
    return (receiver as? KtNameReferenceExpression)?.referencedVariable(bindingContext)
}
