package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtBackingField
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDelegatedSuperTypeEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.findDescendantOfType
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/**
 * Reports `var` properties since mutable state is likely to lead to bugs, prefer a `val` or a
 * reactive type such as a `Flow`. An exception is made for `var`s implemented with a delegate
 * matching one of the `allowedDelegates` regexes, which is particularly common with Compose. Set
 * `allowPrivateAndLocal` to allow `var`s in private declarations and local scopes. An `override var`
 * in an object literal is not local if the literal is the value of a non-private property or a
 * delegation target. `lateinit var`s are left to `NoLateinitVar`.
 *
 * <noncompliant>
 * var counter = 0
 * </noncompliant>
 *
 * <compliant>
 * var counter by remember { mutableStateOf(0) }
 * </compliant>
 */
class AvoidVarsExceptWithDelegate(config: Config) :
    Rule(
        config,
        "Variables shouldn't be used except with delegates",
    ) {
    @Configuration("regexes of delegate names that permit a var, e.g. Compose's remember and mutableStateOf")
    private val allowedDelegates: List<Regex> by config(listOf("remember\\w*", "mutableState\\w*")) {
        it.map(String::toRegex)
    }

    @Suppress("BooleanPropertyNaming")
    @Configuration(
        "allow vars in private declarations and local scopes (function, lambda, accessor, and init bodies)",
    )
    private val allowPrivateAndLocal: Boolean by config(false)

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.isReportableVar()) reportVar(property)
    }

    private fun KtProperty.isReportableVar(): Boolean =
        isVar && !hasModifier(KtTokens.LATEINIT_KEYWORD) && !(allowPrivateAndLocal && isPrivateOrLocal())

    private fun reportVar(property: KtProperty) {
        property.delegate?.let { delegate ->
            val delegateName = delegate
                .findDescendantOfType<KtNameReferenceExpression>()
                ?.getReferencedName()

            if (delegateName == null || !allowedDelegates.any { it.matches(delegateName) }) {
                report(
                    Finding(
                        entity = Entity.from(property),
                        message = "Property ${property.name.orEmpty()} is a delegated `var`iable but the delegate is " +
                            "not allowed. Change to val or configure allowed delegates regex list",
                    ),
                )
            }
        } ?: run {
            report(
                Finding(
                    entity = Entity.from(property),
                    message = "Property ${property.name.orEmpty()} is a `var`iable, please make it a val.",
                ),
            )
        }
    }
}

// Private or local itself, or declared in something that is, e.g. a member of a private class.
private fun KtProperty.isPrivateOrLocal(): Boolean = isLocal || parentsWithSelf.any { it.isHiddenFor(this) }

// Only an override var declared directly in an object literal can be reached outside it, through its supertype, and
// only if a declaration exposes the literal.
private fun PsiElement.isHiddenFor(property: KtProperty): Boolean = when {
    (this as? KtNamedDeclaration)?.isPrivate() == true -> true
    this is KtObjectDeclaration && isObjectLiteral() -> !property.isDirectOverrideIn(this) || !isExposedValue()
    else -> (this as? KtClassOrObject)?.isLocal == true
}

private fun KtProperty.isDirectOverrideIn(owner: KtObjectDeclaration): Boolean =
    parent == owner.body && hasModifier(KtTokens.OVERRIDE_KEYWORD)

// Whether the nearest declaration around this object literal exposes it as its value. The other places for a literal,
// e.g. a call argument or a function parameter's default, are local to the code that uses it.
private fun KtObjectDeclaration.isExposedValue(): Boolean =
    getStrictParentOfType<KtDeclaration>()?.exposedValues().orEmpty().any { it.canYield(this) }

// A private declaration is hidden before this matters.
private fun KtDeclaration.exposedValues(): List<KtExpression> = when (this) {
    is KtProperty -> listOfNotNull(initializer.takeUnless { isLocal })
    is KtBackingField -> listOfNotNull(initializer)
    is KtParameter -> listOfNotNull(defaultValue.takeIf { hasValOrVar() })
    is KtClassOrObject -> superTypeListEntries.mapNotNull { (it as? KtDelegatedSuperTypeEntry)?.delegateExpression }
    else -> emptyList()
}

private fun KtExpression.canYield(literal: KtObjectDeclaration): Boolean =
    (this as? KtObjectLiteralExpression)?.objectDeclaration == literal || results().any { it.canYield(literal) }

// The parts of this expression that its value can come from.
private fun KtExpression.results(): List<KtExpression> = when (this) {
    is KtParenthesizedExpression -> listOfNotNull(expression)
    is KtAnnotatedExpression -> listOfNotNull(baseExpression)
    is KtLabeledExpression -> listOfNotNull(baseExpression)
    is KtPostfixExpression -> listOfNotNull(baseExpression.takeIf { operationToken == KtTokens.EXCLEXCL })
    is KtBinaryExpressionWithTypeRHS -> listOf(left)
    is KtBinaryExpression -> listOfNotNull(left, right).takeIf { operationToken == KtTokens.ELVIS }.orEmpty()
    is KtQualifiedExpression -> listOf(receiverExpression).filter { canReturnReceiver() }
    is KtBlockExpression -> listOfNotNull(statements.lastOrNull())
    is KtIfExpression -> listOfNotNull(then, `else`)
    is KtWhenExpression -> entries.mapNotNull { it.expression }
    is KtTryExpression -> listOf(tryBlock) + catchClauses.mapNotNull { it.catchBody }
    else -> emptyList()
}

private fun KtQualifiedExpression.canReturnReceiver(): Boolean {
    val call = selectorExpression as? KtCallExpression ?: return false
    val callee = call.calleeExpression as? KtNameReferenceExpression
    return call.valueArguments.size == 1 && callee?.getReferencedName() in RECEIVER_RETURNING_CALLS
}

private val RECEIVER_RETURNING_CALLS = setOf("also", "apply", "takeIf", "takeUnless")
