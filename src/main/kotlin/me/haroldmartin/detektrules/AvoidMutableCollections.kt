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
import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.descriptors.PropertyGetterDescriptor
import org.jetbrains.kotlin.js.descriptorUtils.getKotlinTypeFqName
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.anyDescendantOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.bindingContextUtil.getAbbreviatedTypeOrType
import org.jetbrains.kotlin.resolve.bindingContextUtil.getTargetFunctionDescriptor
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.isFlexible
import org.jetbrains.kotlin.types.typeUtil.supertypes

/**
 * Reports declarations of mutable collection types, e.g. `MutableList`, since shared mutable state
 * can lead to unexpected behavior. Prefer read-only collections and functional transformations.
 * Each declaration is reported once: explicit types (of properties, parameters, receivers, and
 * return values), expressions that create or return a mutable collection, and untyped
 * declarations that alias an existing mutable value, e.g. `val alias = source`. Later uses of an
 * already-declared mutable value, e.g. `source.add(1)`, are not reported again. Expressions inside
 * the standard library collection builders (`buildList`, `buildSet`, and `buildMap`) and
 * kotlinx.collections.immutable's `mutate` are not reported, since their whole purpose is
 * localized mutation that produces a read-only collection. Set `allowPrivateAndLocal` to allow
 * mutable collections in private declarations and inside function bodies. Platform types from Java
 * interop, e.g. `(MutableList..List)`, are not reported since they are only possibly mutable.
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
    @Configuration("allow mutable collections in private declarations and local (function body) scopes")
    private val allowPrivateAndLocal: Boolean by config(false)

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val type = expression.reportableCollectionType() ?: return
        val receiver = expression.getQualifiedExpressionForSelector()
            ?.takeIf { it.returnsReceiver(bindingContext) }
            ?.receiverExpression
        // An earlier call in the chain can report the same collection before it reaches this selector.
        val isCoveredByReceiver = generateSequence(receiver) { it.receiverSource(bindingContext) }
            .mapNotNull { ((it as? KtQualifiedExpression)?.selectorExpression ?: it) as? KtCallExpression }
            .any { it.reportableCollectionType() != null }
        if (!isCoveredByReceiver) {
            reportMutableCollection(expression, type)
        }
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        (property.initializer ?: property.getter?.bodyExpression)?.reportInferredMutableType()
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val isLocal = function.isLocal || function.parents.filterIsInstance<KtClassOrObject>().any { it.isLocal }
        val isExposed = function.name != null && !isLocal &&
            !function.isPrivate() && !function.isInPrivateOrLocalScope()
        function.bodyExpression?.reportInferredMutableType(isExposed)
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
        if (type.isMutableCollection && !(allowPrivateAndLocal && typeReference.isInPrivateOrLocalScope())) {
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

    private fun KtExpression.reportInferredMutableType(isExposed: Boolean = false) {
        val type = inferredDeclarationType(bindingContext)?.takeIf { it.isMutableCollection } ?: return
        val isAllowedScope = allowPrivateAndLocal && !isExposed && isInPrivateOrLocalScope()
        if (!isAllowedScope && !isInsideCollectionBuilder(bindingContext)) {
            reportMutableCollection(KtPsiUtil.safeDeparenthesize(this), type)
        }
    }

    private fun KtElement.isCollectionUseAllowed(): Boolean =
        isInsideCollectionBuilder(bindingContext) || allowPrivateAndLocal && isInPrivateOrLocalScope()

    private fun KtCallExpression.reportableCollectionType(): KotlinType? {
        val type = getType(bindingContext)
            ?.takeIf { it.isMutableCollection && !isCollectionUseAllowed() }
            ?: return null
        val declaredType = getStrictParentOfType<KtCallableDeclaration>()?.typeReference
        val isCoveredByResult = generateSequence<KtExpression>(this) { it.enclosingResult() }.any { result ->
            result.inferredDeclarationType(bindingContext)?.isMutableCollection == true ||
                result.resultGetterTypeReference(bindingContext).covers(type, bindingContext)
        }
        return type.takeUnless { isCoveredByResult || declaredType.covers(type, bindingContext) }
    }

    // Follow expressions contributing to the result. Arguments, conditions, and nested lambda bodies are separate.
    private fun KtExpression.enclosingResult(): KtExpression? = when (val enclosing = parent) {
        is KtParenthesizedExpression,
        is KtAnnotatedExpression,
        is KtLabeledExpression,
        is KtBinaryExpressionWithTypeRHS,
        -> enclosing
        is KtPostfixExpression -> enclosing.takeIf { it.operationToken == KtTokens.EXCLEXCL }
        is KtQualifiedExpression -> enclosing.takeIf { qualified ->
            qualified.selectorExpression == this || qualified.returnsReceiver(bindingContext)
        }
        is KtBlockExpression -> enclosing.takeIf { it.statements.lastOrNull() == this }
        is KtContainerNode -> when (enclosing.node.elementType) {
            KtNodeTypes.THEN, KtNodeTypes.ELSE -> enclosing.parent as? KtIfExpression
            else -> null
        }
        is KtWhenEntry -> enclosing.parent as? KtWhenExpression
        is KtTryExpression -> enclosing
        is KtCatchClause -> enclosing.parent as? KtTryExpression
        is KtBinaryExpression -> enclosing.takeIf { it.operationToken == KtTokens.ELVIS }
        else -> null
    }
}

private fun KtExpression.receiverSource(bindingContext: BindingContext): KtExpression? = when (this) {
    is KtQualifiedExpression -> receiverExpression.takeIf { returnsReceiver(bindingContext) }
    is KtBinaryExpressionWithTypeRHS -> left
    is KtPostfixExpression -> baseExpression.takeIf { operationToken == KtTokens.EXCLEXCL }
    else -> KtPsiUtil.deparenthesizeOnce(this).takeUnless { it == this }
}

private fun KtQualifiedExpression.returnsReceiver(bindingContext: BindingContext): Boolean {
    val call = selectorExpression as? KtCallExpression
    val descriptor = call?.resolvedDescriptor(bindingContext) ?: return false
    val name = descriptor.fqNameSafe.asString()
    return when (name) {
        "kotlin.let", "kotlin.run" -> {
            val argument = call.valueArguments.singleOrNull()?.getArgumentExpression()
            val lambda = KtPsiUtil.deparenthesize(argument) as? KtLambdaExpression
            descriptor.extensionReceiverParameter != null && lambda?.returnsReceiver(bindingContext) == true
        }
        else -> {
            name in RECEIVER_RETURNING_FQ_NAMES
        }
    }
}

private fun KtLambdaExpression.returnsReceiver(bindingContext: BindingContext): Boolean {
    val function = bindingContext[BindingContext.FUNCTION, functionLiteral] ?: return false
    val result = bodyExpression?.run { KtPsiUtil.deparenthesize(statements.lastOrNull()) }
    return when (result) {
        is KtNameReferenceExpression -> {
            val parameter = function.valueParameters.singleOrNull()
            parameter != null && bindingContext[BindingContext.REFERENCE_TARGET, result] == parameter
        }
        is KtThisExpression -> {
            val receiver = function.extensionReceiverParameter
            receiver != null &&
                bindingContext[BindingContext.THIS_REFERENCE_TARGET, result.instanceReference] == receiver
        }
        else -> {
            false
        }
    } && !anyDescendantOfType<KtReturnExpression> { it.getTargetFunctionDescriptor(bindingContext) == function }
}

private val RECEIVER_RETURNING_FQ_NAMES = setOf(
    "kotlin.apply",
    "kotlin.also",
    "kotlin.takeIf",
    "kotlin.takeUnless",
    "kotlin.collections.onEach",
    "kotlin.collections.onEachIndexed",
)

// Destructured lambda and loop parameters only read elements, like plain lambda and loop parameters.
private val KtDestructuringDeclarationEntry.isInParameter: Boolean
    get() = (parent as? KtDestructuringDeclaration)?.parent is KtParameter

private val BUILDER_FUNCTION_FQ_NAMES = setOf(
    "kotlin.collections.buildList",
    "kotlin.collections.buildSet",
    "kotlin.collections.buildMap",
    "kotlinx.collections.immutable.mutate",
)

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

// A type written on the getter covers the value of the property, including its backing initializer.
private fun KtExpression.resultGetterTypeReference(bindingContext: BindingContext): KtTypeReference? {
    val property = when (val declaration = parent) {
        is KtProperty -> declaration.takeIf { it.initializer == this }
        is KtPropertyAccessor -> declaration.takeIf { it.isGetter && !it.hasBlockBody() }?.property
        is KtReturnExpression -> declaration.takeIf { it.returnedExpression == this }
            ?.targetGetter(bindingContext)
            ?.property
        else -> null
    }
    return property?.takeIf { it.typeReference == null }?.getter?.returnTypeReference
}

private fun KtReturnExpression.targetGetter(bindingContext: BindingContext): KtPropertyAccessor? {
    val target = getTargetFunctionDescriptor(bindingContext) as? PropertyGetterDescriptor ?: return null
    return parents.filterIsInstance<KtPropertyAccessor>()
        .firstOrNull { bindingContext[BindingContext.PROPERTY_ACCESSOR, it] == target }
}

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

private fun PsiElement.isInPrivateOrLocalScope(): Boolean =
    parents.filterIsInstance<KtNamedDeclaration>().any { it.isPrivate() } ||
        parents.filterIsInstance<KtFunction>().any { it.bodyExpression?.isAncestor(this, strict = false) == true }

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
