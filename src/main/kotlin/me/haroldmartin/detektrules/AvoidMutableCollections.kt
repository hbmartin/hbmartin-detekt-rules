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
import org.jetbrains.kotlin.js.descriptorUtils.getKotlinTypeFqName
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.getOutermostParenthesizerOrThis
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.bindingContextUtil.getAbbreviatedTypeOrType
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

    override fun visitReferenceExpression(expression: KtReferenceExpression) {
        super.visitReferenceExpression(expression)
        val reported = expression.reportableExpression() ?: return
        val type = expression.getType(bindingContext)
        if (type != null && type.isMutableCollection && !reported.isCoveredOrAllowed(type)) {
            report(
                CodeSmell(
                    issue = issue,
                    entity = Entity.from(reported),
                    message = "Mutable collection type $type used in ${reported.text}",
                ),
            )
        }
    }

    override fun visitTypeReference(typeReference: KtTypeReference) {
        super.visitTypeReference(typeReference)
        val type = typeReference.getAbbreviatedTypeOrType(bindingContext) ?: return
        if (type.isMutableCollection && !(allowPrivateAndLocal && typeReference.isInPrivateOrLocalScope())) {
            report(
                CodeSmell(
                    issue = issue,
                    entity = Entity.from(typeReference),
                    message = "Mutable collection type $type used in ${typeReference.text}",
                ),
            )
        }
    }

    private fun KtExpression.isCoveredOrAllowed(type: KotlinType): Boolean =
        isCoveredByDeclaredType(type, bindingContext) ||
            isInsideCollectionBuilder(bindingContext) ||
            allowPrivateAndLocal && isInPrivateOrLocalScope()
}

private val BUILDER_FUNCTION_FQ_NAMES = setOf(
    "kotlin.collections.buildList",
    "kotlin.collections.buildSet",
    "kotlin.collections.buildMap",
    "kotlinx.collections.immutable.mutate",
)

// Calls create or return a collection, so they are always candidates. Reads of an existing value
// (`x`, `obj.items`, `xs[0]`) were already reported where that value was declared, unless the read is
// the entire initializer or expression body of an untyped declaration, which implicitly re-declares
// the mutable type, e.g. `val alias = source`.
private fun KtReferenceExpression.reportableExpression(): KtExpression? = when (this) {
    is KtSimpleNameExpression, is KtArrayAccessExpression -> aliasingDeclarationBody()
    else -> this
}

private fun KtExpression.aliasingDeclarationBody(): KtExpression? =
    getQualifiedExpressionForSelectorOrThis().takeIf { it.isUntypedDeclarationBody() }

private fun KtExpression.isUntypedDeclarationBody(): Boolean {
    val body = getOutermostParenthesizerOrThis()
    return when (val declaration = body.parent) {
        is KtProperty -> declaration.typeReference == null && declaration.initializer == body
        is KtNamedFunction -> declaration.typeReference == null && declaration.bodyExpression == body
        is KtPropertyAccessor -> declaration.isUntypedGetter() && declaration.bodyExpression == body
        else -> false
    }
}

private fun KtPropertyAccessor.isUntypedGetter(): Boolean =
    isGetter && returnTypeReference == null && property.typeReference == null

// The declaration's explicit type reference already reports this type, so don't report it twice.
private fun KtExpression.isCoveredByDeclaredType(type: KotlinType, bindingContext: BindingContext): Boolean =
    getStrictParentOfType<KtCallableDeclaration>()
        ?.typeReference
        ?.getAbbreviatedTypeOrType(bindingContext)
        ?.let { declared ->
            declared.isMutableCollection && KotlinTypeChecker.DEFAULT.isSubtypeOf(type, declared)
        } == true

private fun KtExpression.isInsideCollectionBuilder(bindingContext: BindingContext): Boolean = parents
    .filterIsInstance<KtCallExpression>()
    .mapNotNull { it.calleeExpression as? KtNameReferenceExpression }
    .any { callee ->
        bindingContext[BindingContext.REFERENCE_TARGET, callee]?.run {
            fqNameSafe.asString() in BUILDER_FUNCTION_FQ_NAMES
        } == true
    }

private fun PsiElement.isInPrivateOrLocalScope(): Boolean =
    parents.filterIsInstance<KtNamedDeclaration>().any { it.isPrivate() } ||
        getStrictParentOfType<KtFunction>()?.bodyExpression?.isAncestor(this) == true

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
