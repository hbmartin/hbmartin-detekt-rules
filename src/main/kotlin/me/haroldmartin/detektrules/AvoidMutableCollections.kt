package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import io.gitlab.arturbosch.detekt.api.config
import io.gitlab.arturbosch.detekt.api.internal.Configuration
import io.gitlab.arturbosch.detekt.api.internal.RequiresTypeResolution
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.descriptors.impl.SyntheticFieldDescriptor
import org.jetbrains.kotlin.js.descriptorUtils.getKotlinTypeFqName
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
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
import org.jetbrains.kotlin.types.typeUtil.supertypes

/**
 * Reports declarations of mutable collection types, e.g. `MutableList`, since shared mutable state
 * can lead to unexpected behavior. Prefer read-only collections and functional transformations.
 * Each collection is reported once: explicit types (of properties, parameters, receivers, and
 * return values), expressions that create or return a mutable collection, and untyped
 * declarations that alias an existing mutable value, e.g. `val alias = source`. A value passed
 * through a call that returns it or a view of it, e.g. `also`, `let { it }`, `run { ... }`, or `keys`,
 * is the same collection. Later uses of an already-declared mutable value, e.g. `source.add(1)` or
 * `source.apply { clear() }`, are not reported again. Expressions inside the standard library
 * collection builders (`buildList`, `buildSet`, and `buildMap`) and kotlinx.collections.immutable's
 * `mutate` are not reported, since their whole purpose is localized mutation that produces a read-only
 * collection. Set `allowPrivateAndLocal` to allow mutable collections in private declarations and local
 * scopes (function, lambda, accessor, and `init` bodies); a non-private function or property whose
 * inferred type is a mutable collection, e.g. `fun make() = mutableListOf(1)`, is still reported.
 * Platform types from Java interop, e.g. `(MutableList..List)`, are not reported since they are only
 * possibly mutable.
 *
 * <noncompliant>
 * val things = mutableListOf("hi")
 * fun makeThings(): MutableList<String> = mutableListOf()
 * fun alias(source: MutableList<String>) = source
 * </noncompliant>
 *
 * <compliant>
 * val things = listOf("hi")
 * val builtThings = buildList { add("hi") }
 * val persisted = persistentListOf("hi").mutate { it.add("bye") }
 * </compliant>
 */
@RequiresTypeResolution
class AvoidMutableCollections(config: Config) : Rule(config) {
    override val issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.CodeSmell,
        description = "Using mutable collections can lead to unexpected behavior.",
        debt = Debt.TWENTY_MINS,
    )

    @Suppress("BooleanPropertyNaming")
    @Configuration(
        "allow mutable collections in private declarations and local scopes (function, lambda, accessor, " +
            "and init bodies), except where a non-private declaration's inferred type is mutable",
    )
    private val allowPrivateAndLocal: Boolean by config(false)

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val type = expression.reportableCollectionType() ?: return
        // A call returning its receiver or its lambda's result returns a collection reported where it was made.
        val receiver = expression.getQualifiedExpressionForSelector()
            ?.takeIf { expression.sharesReceiver(bindingContext) }
            ?.receiverExpression
        val isCoveredBySource = expression.sharedImplicitReceiver(bindingContext) != null ||
            (listOfNotNull(receiver) + expression.valueParts(bindingContext)).asSequence()
                .flatMap { it.valueSources(bindingContext) }
                .any { it.isReportedSource() }
        if (!isCoveredBySource) {
            reportMutableCollection(expression, type)
        }
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        (property.initializer ?: property.getter?.bodyExpression)
            ?.reportInferredMutableType(property.isExposed(bindingContext))
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        function.bodyExpression?.reportInferredMutableType(function.isExposed(bindingContext))
    }

    override fun visitDestructuringDeclarationEntry(entry: KtDestructuringDeclarationEntry) {
        super.visitDestructuringDeclarationEntry(entry)
        if (entry.typeReference != null || entry.nameIdentifier?.text == "_" || entry.isInParameter) return
        val type = bindingContext[BindingContext.COMPONENT_RESOLVED_CALL, entry]?.run { resultingDescriptor.returnType }
        if (type?.isMutableCollection == true && !entry.isCollectionUseAllowed()) {
            reportMutableCollection(entry, type)
        }
    }

    override fun visitTypeReference(typeReference: KtTypeReference) {
        super.visitTypeReference(typeReference)
        val type = typeReference.getAbbreviatedTypeOrType(bindingContext) ?: return
        val isAllowedScope = allowPrivateAndLocal && typeReference.isInPrivateOrLocalScope(bindingContext)
        if (type.isMutableCollection && !isAllowedScope) {
            reportMutableCollection(typeReference, type)
        }
    }

    private fun reportMutableCollection(element: KtElement, type: KotlinType) {
        report(
            CodeSmell(
                issue = issue,
                entity = Entity.from(element),
                message = "Mutable collection type $type used in ${element.text}",
            ),
        )
    }

    private fun KtExpression.reportInferredMutableType(isExposed: Boolean) {
        val type = inferredDeclarationType(bindingContext)?.takeIf { it.isMutableCollection } ?: return
        val isAllowedScope = allowPrivateAndLocal && !isExposed && isInPrivateOrLocalScope(bindingContext)
        if (!isAllowedScope && !isInsideCollectionBuilder(bindingContext)) {
            reportMutableCollection(KtPsiUtil.safeDeparenthesize(this), type)
        }
    }

    private fun KtElement.isCollectionUseAllowed(): Boolean =
        isInsideCollectionBuilder(bindingContext) || allowPrivateAndLocal && isInPrivateOrLocalScope(bindingContext)

    private fun KtCallExpression.reportableCollectionType(): KotlinType? {
        val type = getType(bindingContext)
            ?.takeIf { it.isMutableCollection && !isCollectionUseAllowed() }
            ?: return null
        val isCoveredByResult = generateSequence<KtExpression>(this) { it.enclosingResult(bindingContext) }
            .any { result ->
                result.inferredDeclarationType(bindingContext)?.isMutableCollection == true ||
                    result.declaredResultType(bindingContext).covers(type, bindingContext)
            }
        return type.takeUnless { isCoveredByResult }
    }

    // A value already reported where it was made, declared, or cast, so a call returning it is not reported again.
    private fun KtExpression.isReportedSource(): Boolean = when (this) {
        is KtCallExpression -> reportableCollectionType() != null
        is KtBinaryExpressionWithTypeRHS -> !isCollectionUseAllowed() &&
            right?.getAbbreviatedTypeOrType(bindingContext)?.isMutableCollection == true
        is KtThisExpression -> !isCollectionUseAllowed()
        is KtNameReferenceExpression -> !isCollectionUseAllowed() &&
            bindingContext[BindingContext.REFERENCE_TARGET, this].isDeclaredVariable()
        else -> false
    }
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

// Parameters, locals, and source properties are reported where they are declared, but a library's property is not.
private fun DeclarationDescriptor?.isDeclaredVariable(): Boolean = when (this) {
    is PropertyDescriptor -> DescriptorToSourceUtils.descriptorToDeclaration(this) != null
    is VariableDescriptor -> true
    else -> false
}

private fun KtExpression.inferredDeclarationType(bindingContext: BindingContext): KotlinType? =
    when (val declaration = parent) {
        is KtProperty -> declaration.takeIf { it.declaredTypeReference == null }
            ?.let { bindingContext[BindingContext.VARIABLE, it]?.type }
        is KtNamedFunction -> declaration.takeIf { it.typeReference == null && !it.hasBlockBody() }
            ?.let { bindingContext[BindingContext.FUNCTION, it]?.returnType }
        is KtPropertyAccessor -> declaration.takeIf { it.isInferredExpressionGetter() }
            ?.let { bindingContext[BindingContext.VARIABLE, it.property]?.type }
        else -> null
    }

private fun KtPropertyAccessor.isInferredExpressionGetter(): Boolean =
    isGetter && !hasBlockBody() && returnTypeReference == null &&
        property.typeReference == null && property.initializer == null

// The type written where this expression becomes a declaration's value: a property, a parameter default, or the
// result of a function or getter. A getter's type covers the backing initializer only if it can return `field`.
private fun KtExpression.declaredResultType(bindingContext: BindingContext): KtTypeReference? =
    when (val declaration = parent) {
        is KtProperty -> declaration.takeIf { it.initializer == this }?.let { property ->
            property.typeReference ?: property.getter?.takeIf { it.returnsField(bindingContext) }?.returnTypeReference
        }
        is KtParameter -> declaration.takeIf { it.defaultValue == this }?.typeReference
        is KtReturnExpression -> declaration.takeIf { it.returnedExpression == this }
            ?.getTargetFunctionDescriptor(bindingContext)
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

private fun KtPropertyAccessor.returnsField(bindingContext: BindingContext): Boolean =
    resultExpressions(bindingContext).asSequence()
        .flatMap { it.valueSources(bindingContext) }
        .filterIsInstance<KtNameReferenceExpression>()
        .any { bindingContext[BindingContext.REFERENCE_TARGET, it] is SyntheticFieldDescriptor }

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
    get() = !isFlexible() &&
        (
            getKotlinTypeFqName(false).isMutableCollection ||
                supertypes()
                    .map { it.getKotlinTypeFqName(false) }
                    .any { it.isMutableCollection }
            )

private val String.isMutableCollection: Boolean
    get() = startsWith("kotlin.collections.") && contains("Mutable")
