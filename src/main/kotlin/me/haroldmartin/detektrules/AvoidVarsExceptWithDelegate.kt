package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.findDescendantOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/**
 * Reports `var` properties since mutable state is likely to lead to bugs, prefer a `val` or a
 * reactive type such as a `Flow`. An exception is made for `var`s implemented with a delegate
 * matching one of the `allowedDelegates` regexes, which is particularly common with Compose. Set
 * `allowPrivateAndLocal` to allow `var`s in private declarations and local scopes. `lateinit var`s
 * are left to `NoLateinitVar`.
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
// An override var declared directly on an exposed object literal remains reachable via its supertype,
// whereas non-override members of an object literal cannot be reached outside it.
private fun KtProperty.isPrivateOrLocal(): Boolean = isLocal || parentsWithSelf.any { it.isHiddenFor(this) }

private fun PsiElement.isHiddenFor(property: KtProperty): Boolean = when {
    (this as? KtNamedDeclaration)?.isPrivate() == true -> true
    this is KtAnonymousInitializer -> true
    this is KtDeclarationWithBody -> bodyExpression?.isAncestor(property, strict = false) == true
    this is KtObjectDeclaration && isObjectLiteral() -> !property.isDirectOverrideIn(this)
    this is KtClassOrObject -> isLocal
    else -> false
}

private fun KtProperty.isDirectOverrideIn(owner: KtObjectDeclaration): Boolean =
    parent == owner.body && hasModifier(KtTokens.OVERRIDE_KEYWORD)
