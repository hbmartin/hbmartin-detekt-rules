package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.findDescendantOfType
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/**
 * Reports `var` properties and local variables since mutable state is likely to lead to bugs, prefer
 * a `val` or a reactive type such as a `Flow`. An exception is made for `var`s implemented with a
 * delegate matching one of the `allowedDelegates` regexes, which is particularly common with
 * Compose. By default the rule checks every scope, including the body of a function. Set
 * `allowPrivateAndLocal` to allow `var`s in private declarations and local scopes, and set the same
 * option on `AvoidMutableCollections` to allow a plain local loop that fills a list. An
 * `override var` is not reported, since the rule has no type resolution and cannot distinguish
 * implementing an inherited `var` (reported where it is written) from overriding a `val` with a `var`.
 * An `actual var` is not reported either: it has to match its `expect` declaration, which is reported
 * where it is written. `lateinit var`s are left to `NoLateinitVar`.
 *
 * <noncompliant>
 * var counter = 0
 * </noncompliant>
 *
 * <compliant>
 * var counter by remember { mutableStateOf(0) }
 * var count by mutableIntStateOf(0)
 * </compliant>
 */
class AvoidVarsExceptWithDelegate(config: Config) :
    Rule(
        config,
        "Variables shouldn't be used except with delegates",
    ) {
    @Configuration("regexes of delegate names that permit a var, e.g. Compose's remember and mutableStateOf")
    private val allowedDelegates: List<Regex> by config(DEFAULT_ALLOWED_DELEGATES) {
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
        isVar && UNREPORTED_MODIFIERS.none(::hasModifier) && !(allowPrivateAndLocal && isPrivateOrLocal())

    private fun reportVar(property: KtProperty) {
        val kind = if (property.isLocal) "Variable" else "Property"
        property.delegate?.let { delegate ->
            val delegateName = delegate
                .findDescendantOfType<KtNameReferenceExpression>()
                ?.getReferencedName()

            if (delegateName == null || !allowedDelegates.any { it.matches(delegateName) }) {
                report(
                    Finding(
                        entity = Entity.from(property),
                        message = "$kind ${property.name.orEmpty()} is a delegated `var`iable but the delegate is " +
                            "not allowed. Change to val or configure allowed delegates regex list",
                    ),
                )
            }
        } ?: run {
            report(
                Finding(
                    entity = Entity.from(property),
                    message = "$kind ${property.name.orEmpty()} is a `var`iable, please make it a val.",
                ),
            )
        }
    }
}

// `mutable\w*StateOf` adds Compose's primitive state holders, such as `mutableIntStateOf`.
private val DEFAULT_ALLOWED_DELEGATES = listOf("remember\\w*", "mutableState\\w*", "mutable\\w*StateOf")

// A `lateinit var` is left to NoLateinitVar, `override var` is skipped without type resolution, and an `actual var`
// has to be the `var` that its `expect` declaration is.
private val UNREPORTED_MODIFIERS =
    listOf(KtTokens.LATEINIT_KEYWORD, KtTokens.OVERRIDE_KEYWORD, KtTokens.ACTUAL_KEYWORD)

// Private or local itself, or declared in something that is, e.g. a member of a private class.
private fun KtProperty.isPrivateOrLocal(): Boolean = isLocal || parentsWithSelf.any { it.isHidden() }

// Nothing outside an object literal can name the members that it declares itself.
private fun PsiElement.isHidden(): Boolean = when {
    (this as? KtNamedDeclaration)?.isPrivate() == true -> true
    this is KtObjectDeclaration && isObjectLiteral() -> true
    else -> (this as? KtClassOrObject)?.isLocal == true
}
