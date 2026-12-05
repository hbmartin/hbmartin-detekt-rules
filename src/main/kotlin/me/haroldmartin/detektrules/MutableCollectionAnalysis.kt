package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.descriptors.impl.SyntheticFieldDescriptor
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.bindingContextUtil.getAbbreviatedTypeOrType
import org.jetbrains.kotlin.resolve.bindingContextUtil.getTargetFunctionDescriptor
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.source.getPsi
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.isFlexible
import org.jetbrains.kotlin.types.typeUtil.isTypeParameter
import org.jetbrains.kotlin.types.typeUtil.supertypes
import java.util.IdentityHashMap

// The rule's reporting and value-flow decisions for a single file.
internal class MutableCollectionAnalysis(
    private val bindingContext: BindingContext,
    private val isPrivateAndLocalAllowed: Boolean,
    languageVersionSettings: LanguageVersionSettings,
) {
    // Write coverage must stay independent of the smart-cast index. The origin walk can follow scope calls
    // through to their casts or producers, without consulting a smart cast of its own.
    private val valueFlow = MutableValueFlow(bindingContext, languageVersionSettings, ::reportableType) { value ->
        when (value) {
            is KtCallExpression -> reportableCallType(value, isProducerOnly = true) != null
            is KtBinaryExpressionWithTypeRHS -> value.isReportedSource()
            else -> false
        }
    }

    private val callTypes = CallTypeCache { expression ->
        expression.reportableCollectionType()?.takeUnless {
            expression.isCoveredBySource(valueFlow) { source -> source.isReportedSource() }
        }
    }

    // The write lookup can only prove a call reports directly if there are no other sources to check, so it never
    // searches them and needs no cache.
    fun reportableCallType(expression: KtCallExpression, isProducerOnly: Boolean = false): KotlinType? =
        if (isProducerOnly) {
            expression.reportableCollectionType()?.takeUnless { expression.isCoveredBySource(valueFlow) { true } }
        } else {
            callTypes.resolve(expression)
        }

    fun reportableInferredType(value: KtExpression, declaration: KtNamedDeclaration): KotlinType? {
        val type = value.inferredDeclarationType(bindingContext)?.takeIf { it.isMutableCollection } ?: return null
        val isAllowedScope = isPrivateAndLocalAllowed &&
            !declaration.isExposed(valueFlow) && value.isInPrivateOrLocalScope(valueFlow)
        return type.takeUnless { isAllowedScope || value.isInsideCollectionBuilder(bindingContext) }
    }

    fun reportableType(reference: KtTypeReference): KotlinType? = reference.getAbbreviatedTypeOrType(bindingContext)
        ?.takeIf { it.isMutableCollection }
        ?.takeUnless { isPrivateAndLocalAllowed && reference.isInPrivateOrLocalScope(valueFlow) }

    fun reportableComponentType(entry: KtDestructuringDeclarationEntry): KotlinType? {
        val isImplicitEntry = entry.typeReference == null && entry.nameIdentifier?.text != "_" && !entry.isInParameter
        if (!isImplicitEntry || entry.isCollectionUseAllowed()) return null
        return bindingContext[BindingContext.COMPONENT_RESOLVED_CALL, entry]?.run { resultingDescriptor.returnType }
            ?.takeIf { it.isMutableCollection }
    }

    private fun KtElement.isCollectionUseAllowed(): Boolean =
        isInsideCollectionBuilder(bindingContext) || isPrivateAndLocalAllowed && isInPrivateOrLocalScope(valueFlow)

    private fun KtCallExpression.reportableCollectionType(): KotlinType? {
        val type = getType(bindingContext)
            ?.takeIf { it.isMutableCollection && !isCollectionUseAllowed() }
            ?: return null
        val isCoveredByResult = generateSequence<KtExpression>(this) { it.enclosingResult(valueFlow) }
            .any { result ->
                result.inferredDeclarationType(bindingContext)?.isMutableCollection == true ||
                    result.declaredResultType(valueFlow).covers(type, bindingContext)
            }
        return type.takeUnless { isCoveredByResult }
    }

    // A value already reported where it was made, declared, or cast, so a call returning it is not reported again.
    private fun KtExpression.isReportedSource(followOrigin: Boolean = true): Boolean = when (this) {
        is KtCallExpression -> reportableCollectionType() != null
        is KtBinaryExpressionWithTypeRHS -> !isCollectionUseAllowed() &&
            right?.getAbbreviatedTypeOrType(bindingContext)?.isMutableCollection == true
        is KtThisExpression -> !isCollectionUseAllowed()
        is KtNameReferenceExpression -> !isCollectionUseAllowed() && isCoveredValue(followOrigin)
        else -> false
    }

    private fun KtNameReferenceExpression.isCoveredValue(followOrigin: Boolean): Boolean {
        val variable = referencedVariable(bindingContext) ?: return false
        val declaredType = variable.original.returnType
        // A wrapper covers every value it can supply only if it actually gets a finding. Otherwise the origin walk
        // must reach a reported source on each path. The call memo bounds recursive queries through aliases.
        val isReportedSource = { origin: KtExpression ->
            followOrigin && if (origin is KtCallExpression) {
                reportableCallType(origin) != null
            } else {
                origin.isReportedSource(followOrigin = false)
            }
        }
        // The it/this a forwarding scope call returns stands for its input, which may have no finding of its own. On
        // its own, only a reported check that narrowed it, or a reported type written on it, covers it.
        val isReportedInput = { input: KtExpression ->
            val reference = (input as? KtNameReferenceExpression)?.referencedVariable(bindingContext)
            val parameter = reference?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtParameter
            followOrigin && !input.isCollectionUseAllowed() &&
                (input.hasReportableSmartCast(valueFlow) || parameter?.typeReference?.let(::reportableType) != null)
        }
        return when {
            declaredType?.isMutableCollection == true -> {
                variable.hasReportableDeclaration(isReportedSource)
            }
            hasReportableSmartCast(valueFlow) -> {
                true
            }
            else -> {
                declaredType?.isTypeParameter() == true && isCoveredGenericRead(
                    property = variable,
                    flow = valueFlow,
                    reportableType = ::reportableType,
                    isReportedOrigin = { origin ->
                        origin.allValueOriginsCovered(
                            flow = valueFlow,
                            isCoveredInput = isReportedInput,
                            isCovered = isReportedSource,
                        )
                    },
                )
            }
        }
    }

    // Inspect the declaration rather than the type at the use site, which may be smart-cast or substituted.
    private fun VariableDescriptor.hasReportableDeclaration(isReportedOrigin: (KtExpression) -> Boolean): Boolean =
        when (val declaration = DescriptorToSourceUtils.descriptorToDeclaration(this)) {
            is KtProperty -> {
                declaration.hasReportableDeclaration(isReportedOrigin)
            }
            is KtParameter -> {
                declaration.typeReference?.let { reportableType(it) != null } != false
            }
            is KtDestructuringDeclarationEntry -> {
                declaration.typeReference?.let { reportableType(it) != null }
                    ?: (reportableComponentType(declaration) != null || declaration.isInParameter)
            }
            // Inferred lambda parameters and other implicit bindings still represent an existing collection.
            else -> {
                this !is PropertyDescriptor
            }
        }

    private fun KtProperty.hasReportableDeclaration(isReportedOrigin: (KtExpression) -> Boolean): Boolean {
        val explicitType = declaredTypeReference
        val value = valueExpression(bindingContext)
        return when {
            explicitType != null -> reportableType(explicitType) != null
            value != null -> reportableInferredType(value, this) != null
            else -> isCoveredByDelegate(valueFlow, ::reportableType, isReportedOrigin)
        }
    }
}

// An active call counts as unreported to break a cycle for the current walk. Its callers can observe that
// provisional answer, so none of those active queries can settle a cached result.
private class CallTypeCache(private val evaluate: (KtCallExpression) -> KotlinType?) {
    @Suppress("AvoidMutableCollections")
    private val settled = IdentityHashMap<KtCallExpression, KotlinType?>()

    @Suppress("AvoidMutableCollections")
    private val active = IdentityHashMap<KtCallExpression, Boolean>()

    fun resolve(expression: KtCallExpression): KotlinType? {
        if (settled.containsKey(expression)) return settled[expression]
        return if (active.containsKey(expression)) {
            active.replaceAll { _, _ -> true }
            null
        } else {
            active[expression] = false
            try {
                val type = evaluate(expression)
                if (active[expression] == false) settled[expression] = type
                type
            } finally {
                active.remove(expression)
            }
        }
    }
}

// A call that shares its receiver or returns a lambda's result is covered when one of those values is reported.
private fun KtCallExpression.isCoveredBySource(
    flow: MutableValueFlow,
    isReportedSource: (KtExpression) -> Boolean,
): Boolean {
    val receiver = getQualifiedExpressionForSelector()?.takeIf { flow.sharesReceiver(this) }?.receiverExpression
    val sources = listOfNotNull(receiver) + valueParts(flow)
    return sharedImplicitReceiver(flow) != null ||
        sources.asSequence().flatMap { it.valueSources(flow) }.any(isReportedSource)
}

// Destructured lambda and loop parameters only read elements, like plain lambda and loop parameters.
private val KtDestructuringDeclarationEntry.isInParameter: Boolean
    get() = (parent as? KtDestructuringDeclaration)?.parent is KtParameter

private val BUILDER_FUNCTION_FQ_NAMES = setOf(
    "kotlin.collections.buildList",
    "kotlin.collections.buildSet",
    "kotlin.collections.buildMap",
    "kotlinx.collections.immutable.mutate",
)

// The expression a property's value comes from: its initializer, a `by lazy { ... }` delegate, or its getter's body.
internal fun KtProperty.valueExpression(bindingContext: BindingContext): KtExpression? =
    initializer ?: standardLazyDelegate(bindingContext) ?: getter?.bodyExpression

private fun KtExpression.inferredDeclarationType(bindingContext: BindingContext): KotlinType? =
    when (val declaration = parent) {
        is KtProperty -> declaration.takeIf { it.declaredTypeReference == null }
            ?.let { bindingContext[BindingContext.VARIABLE, it]?.type }
        is KtNamedFunction -> declaration.takeIf { it.typeReference == null && !it.hasBlockBody() }
            ?.let { bindingContext[BindingContext.FUNCTION, it]?.returnType }
        is KtPropertyAccessor -> declaration.takeIf { it.isInferredExpressionGetter() }
            ?.let { bindingContext[BindingContext.VARIABLE, it.property]?.type }
        is KtPropertyDelegate -> lazyProperty(bindingContext)?.takeIf { it.declaredTypeReference == null }
            ?.let { bindingContext[BindingContext.VARIABLE, it]?.type }
        else -> null
    }

private fun KtExpression.lazyProperty(bindingContext: BindingContext): KtProperty? =
    ((parent as? KtPropertyDelegate)?.parent as? KtProperty)?.takeIf { it.standardLazyDelegate(bindingContext) == this }

private fun KtPropertyAccessor.isInferredExpressionGetter(): Boolean =
    isGetter && !hasBlockBody() && returnTypeReference == null &&
        property.typeReference == null && property.initializer == null

// The type written where this expression becomes a declaration's value: a property, a parameter default, or the
// result of a function or getter. A getter's type covers the backing initializer only if it can return `field`.
private fun KtExpression.declaredResultType(flow: MutableValueFlow): KtTypeReference? =
    when (val declaration = parent) {
        is KtProperty -> declaration.takeIf { it.initializer == this }?.let { property ->
            property.typeReference ?: property.getter?.takeIf { it.returnsField(flow) }?.returnTypeReference
        }
        is KtParameter -> declaration.takeIf { it.defaultValue == this }?.typeReference
        is KtPropertyDelegate -> lazyProperty(flow.bindingContext)?.typeReference
        is KtReturnExpression -> declaration.takeIf { it.returnedExpression == this }
            ?.getTargetFunctionDescriptor(flow.bindingContext)
            ?.run { source.getPsi() }
            ?.resultTypeReference()
        is KtDeclarationWithBody -> declaration.takeIf { it.bodyExpression == this && !it.hasBlockBody() }
            ?.resultTypeReference()
        else -> null
    }

private fun PsiElement.resultTypeReference(): KtTypeReference? = when (this) {
    is KtNamedFunction -> typeReference
    is KtPropertyAccessor -> takeIf { it.isGetter }?.run { returnTypeReference ?: property.typeReference }
    else -> null
}

private fun KtPropertyAccessor.returnsField(flow: MutableValueFlow): Boolean =
    resultExpressions(flow.bindingContext).asSequence()
        .flatMap { it.valueSources(flow) }
        .filterIsInstance<KtNameReferenceExpression>()
        .any { flow.bindingContext[BindingContext.REFERENCE_TARGET, it] is SyntheticFieldDescriptor }

// The declaration's explicit type reference already reports this type, so don't report it twice.
private fun KtTypeReference?.covers(type: KotlinType, bindingContext: BindingContext): Boolean =
    this?.getAbbreviatedTypeOrType(bindingContext)
        ?.let { declared ->
            declared.isMutableCollection && KotlinTypeChecker.DEFAULT.isSubtypeOf(type, declared)
        } == true

private fun KtElement.isInsideCollectionBuilder(bindingContext: BindingContext): Boolean = parents
    .filterIsInstance<KtCallExpression>()
    .mapNotNull { it.calleeExpression as? KtNameReferenceExpression }
    .any { callee ->
        bindingContext[BindingContext.REFERENCE_TARGET, callee]?.run {
            fqNameSafe.asString() in BUILDER_FUNCTION_FQ_NAMES
        } == true
    }

// Flexible (platform) types from Java interop are only possibly mutable, so they don't count.
private val KotlinType.isMutableCollection: Boolean
    get() = !isFlexible() && (hasMutableCollectionClassifier || supertypes().any { it.hasMutableCollectionClassifier })

// A type parameter of a mutable class, such as MutableEntry.value's V, is not itself a mutable classifier.
private val KotlinType.hasMutableCollectionClassifier: Boolean
    get() = (constructor.declarationDescriptor as? ClassDescriptor)
        ?.run { fqNameSafe.asString().isMutableCollection } == true

private val String.isMutableCollection: Boolean
    get() = startsWith("kotlin.collections.") && contains("Mutable")
