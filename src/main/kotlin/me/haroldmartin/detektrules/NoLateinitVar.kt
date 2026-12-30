package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtProperty

/**
 * Reports `lateinit var` properties. Accessing a `lateinit` property before it is initialized
 * crashes with `UninitializedPropertyAccessException`, and `lateinit` also forces the property to
 * be mutable. Prefer constructor parameters, a nullable `val`, or lazy initialization. Annotations
 * that legitimately require `lateinit`, e.g. `@Inject`, can be permitted with the
 * `allowedAnnotations` option.
 *
 * **Deprecated**, to be removed in 2.0.0: use detekt's own `LateinitUsage` rule, with its standard
 * `ignoreAnnotated` option in place of `allowedAnnotations`. This rule keeps running until then.
 *
 * <noncompliant>
 * lateinit var thing: Thing
 * </noncompliant>
 *
 * <compliant>
 * val thing: Thing by lazy { Thing() }
 * </compliant>
 */
class NoLateinitVar(config: Config) :
    Rule(
        config,
        "lateinit var properties can crash with UninitializedPropertyAccessException " +
            "and force mutability. Prefer constructor parameters, nullable vals, or lazy initialization. " +
            "Deprecated: use detekt's LateinitUsage, this rule will be removed in 2.0.0.",
    ) {
    @Configuration("annotations that permit a lateinit var, e.g. ['Inject']")
    private val allowedAnnotations: List<String> by config(emptyList<String>())
    private val allowedAnnotationShortNames: Set<String> =
        allowedAnnotations.map { it.substringAfterLast('.') }.toSet()

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.hasModifier(KtTokens.LATEINIT_KEYWORD) && !property.hasAllowedAnnotation()) {
            report(
                Finding(
                    entity = Entity.from(property),
                    message = "Property ${property.name.orEmpty()} is a lateinit var, prefer a constructor " +
                        "parameter, a nullable val, or lazy initialization.",
                ),
            )
        }
    }

    private fun KtProperty.hasAllowedAnnotation(): Boolean =
        annotationEntries.any { it.shortName?.asString() in allowedAnnotationShortNames }
}
