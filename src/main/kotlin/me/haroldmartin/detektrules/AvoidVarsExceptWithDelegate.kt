package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.findDescendantOfType

/**
 * Reports mutable properties and locals. Prefer immutable values or approved delegates. Choose
 * observable state only when changes need observers. Both `allowPrivate` and `allowLocal` default
 * to false. The former allows effectively private properties, the latter allows temporary variables
 * even inside private functions. The rule skips `override var` and `actual var` because, without
 * type resolution, it cannot distinguish
 * implementing an inherited or `expect` `var` (reported where it is written) from overriding or
 * actualizing a `val` with a `var`. `lateinit var`s are left to `NoLateinitVar`.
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
        "Prefer immutable values or approved delegates to mutable state.",
    ) {
    @Configuration("regexes of delegate names that permit a var, e.g. Compose's remember and mutableStateOf")
    private val allowedDelegates: List<Regex> by config(DEFAULT_ALLOWED_DELEGATES) {
        it.map(String::toRegex)
    }

    @Suppress("BooleanPropertyNaming")
    @Configuration("allow vars in effectively private declarations")
    private val allowPrivate: Boolean by config(false)

    @Suppress("BooleanPropertyNaming")
    @Configuration("allow vars in function, lambda, accessor and init bodies")
    private val allowLocal: Boolean by config(false)

    private val scopes by lazy {
        MutableStateScopes(isPrivateAllowed = allowPrivate, isLocalAllowed = allowLocal)
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.isReportableVar()) reportVar(property)
    }

    private fun KtProperty.isReportableVar(): Boolean =
        isVar && UNREPORTED_MODIFIERS.none(::hasModifier) && !scopes.allows(this)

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
                        message = "$kind ${property.name.orEmpty()} uses an unapproved mutable delegate. " +
                            "Use val or choose a delegate listed in allowedDelegates.",
                    ),
                )
            }
        } ?: run {
            report(
                Finding(
                    entity = Entity.from(property),
                    message = "$kind ${property.name.orEmpty()} can change unexpectedly. " +
                        "Prefer val or an approved delegate. Use reactive state only when changes are observed.",
                ),
            )
        }
    }
}

// `mutable\w*StateOf` adds Compose's primitive state holders, such as `mutableIntStateOf`.
private val DEFAULT_ALLOWED_DELEGATES = listOf("remember\\w*", "mutableState\\w*", "mutable\\w*StateOf")

// A `lateinit var` is left to NoLateinitVar; `override var` and `actual var` are skipped without type resolution
// since the rule cannot distinguish implementing a `var` from overriding or actualizing a `val` with a `var`.
private val UNREPORTED_MODIFIERS =
    listOf(KtTokens.LATEINIT_KEYWORD, KtTokens.OVERRIDE_KEYWORD, KtTokens.ACTUAL_KEYWORD)
