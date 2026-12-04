package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.TypeParameterDescriptor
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

// A generic property read, e.g. `box.value` in `class Box<T>(val value: T)`, is covered by the type argument that the
// receiver's or the iterated collection's written type gives it, or by the reported constructor or `to` argument that
// set it.
internal fun KtNameReferenceExpression.isCoveredGenericRead(
    property: VariableDescriptor,
    flow: MutableValueFlow,
    reportableType: (KtTypeReference) -> KotlinType?,
    isReportedOrigin: (KtExpression) -> Boolean,
): Boolean {
    val bindingContext = flow.bindingContext
    val receiver = getQualifiedExpressionForSelector()?.receiverExpression ?: return false
    val parameter = property.original.returnType?.let(TypeUtils::getTypeParameterDescriptorOrNull)
    val writtenArguments = parameter?.let { typeParameter ->
        listOfNotNull(
            receiver.declaredTypeReference(bindingContext)?.typeArgumentFor(typeParameter, bindingContext),
            receiver.iteratedTypeArgument(typeParameter, bindingContext),
        )
    }.orEmpty()
    return writtenArguments.any { reportableType(it) != null } ||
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

// The type written in the declaration of the variable this expression names, e.g. `Box<MutableList<Int>>` for `box`.
private fun KtExpression.declaredTypeReference(bindingContext: BindingContext): KtTypeReference? {
    val variable = (KtPsiUtil.deparenthesize(this) as? KtNameReferenceExpression)?.referencedVariable(bindingContext)
    val declaration = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration)
    return (declaration as? KtCallableDeclaration)?.typeReference
}

// The argument this written type gives a type parameter of its own class, e.g. `MutableList<Int>` for `T` in
// `Box<MutableList<Int>>`.
private fun KtTypeReference.typeArgumentFor(
    parameter: TypeParameterDescriptor,
    bindingContext: BindingContext,
): KtTypeReference? {
    val owner = getAbbreviatedTypeOrType(bindingContext)?.run { constructor.declarationDescriptor }
    return writtenTypeArguments.getOrNull(parameter.index)
        ?.takeIf { owner != null && owner.original == parameter.containingDeclaration.original }
}

// The type argument an iterated collection's written type gives a property of its elements, e.g. `MutableList<Int>`
// for `it.value` in `boxes.forEach { ... }` with `boxes: List<Box<MutableList<Int>>>`. A map's entries take the map's
// type arguments, e.g. with `groups: Map<String, MutableList<Int>>`.
private fun KtExpression.iteratedTypeArgument(
    parameter: TypeParameterDescriptor,
    bindingContext: BindingContext,
): KtTypeReference? {
    val input = iterationInput(bindingContext)?.declaredTypeReference(bindingContext)
    val inputClass = input?.getAbbreviatedTypeOrType(bindingContext)?.fqNameString
    val arguments = input?.writtenTypeArguments.orEmpty()
    val isEntryProperty = parameter.containingDeclaration.fqNameSafe.asString() in MAP_ENTRY_CLASSES
    return when {
        isEntryProperty -> arguments.getOrNull(parameter.index)?.takeIf { inputClass in MAP_CLASSES }
        inputClass in ELEMENT_CLASSES -> arguments.singleOrNull()?.typeArgumentFor(parameter, bindingContext)
        else -> null
    }
}

private val KtTypeReference.writtenTypeArguments: List<KtTypeReference?>
    get() {
        val element = typeElement
        val userType = ((element as? KtNullableType)?.innerType ?: element) as? KtUserType
        return userType?.typeArguments.orEmpty().map { it.typeReference }
    }

private val MAP_ENTRY_CLASSES = setOf("kotlin.collections.Map.Entry", "kotlin.collections.MutableMap.MutableEntry")

private val MAP_CLASSES = setOf("kotlin.collections.Map", "kotlin.collections.MutableMap")

private val ELEMENT_CLASSES = setOf(
    "kotlin.collections.Iterable",
    "kotlin.collections.Collection",
    "kotlin.collections.List",
    "kotlin.collections.Set",
    "kotlin.collections.MutableIterable",
    "kotlin.collections.MutableCollection",
    "kotlin.collections.MutableList",
    "kotlin.collections.MutableSet",
    "kotlin.sequences.Sequence",
)
