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
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

/**
 * Reports standard library `String` conversions such as `toInt()` that throw `NumberFormatException`
 * on malformed input. Prefer the `*OrNull` counterparts, e.g. `toIntOrNull()`, and handle the `null`
 * case. Calls are found whether the receiver is explicit, a safe call, or implicit (e.g. inside
 * `with(text) { }`), as are callable references such as `String::toInt`. The set of forbidden
 * conversions is configurable via the `methods` option.
 *
 * <noncompliant>
 * val port = readLine().orEmpty().toInt()
 * val ports = listOf("80", "443").map(String::toInt)
 * </noncompliant>
 *
 * <compliant>
 * val port = readLine().orEmpty().toIntOrNull() ?: DEFAULT_PORT
 * val ports = listOf("80", "443").mapNotNull(String::toIntOrNull)
 * </compliant>
 */
@RequiresTypeResolution
class AvoidToIntOrThrowingConversions(config: Config) : Rule(config) {
    override val issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.Defect,
        description = "String conversions such as .toInt() throw NumberFormatException on malformed input. " +
            "Prefer the *OrNull variants, e.g. .toIntOrNull(), instead.",
        debt = Debt.FIVE_MINS,
    )

    @Configuration("String conversion methods that throw, each of which has an *OrNull equivalent")
    private val methods: List<String> by config(DEFAULT_THROWING_CONVERSIONS)

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val name = expression.resolvedDescriptor(bindingContext)?.throwingConversionName() ?: return
        val hint = expression.argumentsHint
        report(
            CodeSmell(
                issue = issue,
                entity = Entity.from(expression),
                message = "Use .${name}OrNull$hint instead of .$name$hint " +
                    "in `${expression.getQualifiedExpressionForSelectorOrThis().text}`",
            ),
        )
    }

    override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
        super.visitCallableReferenceExpression(expression)
        val name = expression.resolvedDescriptor(bindingContext)?.throwingConversionName() ?: return
        report(
            CodeSmell(
                issue = issue,
                entity = Entity.from(expression),
                message = "Use ::${name}OrNull instead of ::$name in `${expression.text}`",
            ),
        )
    }

    // Numeric conversions such as `Double.toInt()` live in the `kotlin` package and never throw.
    private fun CallableDescriptor.throwingConversionName(): String? = name.asString().takeIf { candidate ->
        candidate in methods &&
            isInPackage(STDLIB_TEXT_PACKAGES) &&
            declaredReceiverType?.fqNameString == "kotlin.String"
    }
}

private val STDLIB_TEXT_PACKAGES = setOf("kotlin.text")

private val DEFAULT_THROWING_CONVERSIONS = listOf(
    "toInt",
    "toLong",
    "toShort",
    "toByte",
    "toDouble",
    "toFloat",
    "toUInt",
    "toULong",
    "toUShort",
    "toUByte",
    "toBigDecimal",
    "toBigInteger",
    "toBooleanStrict",
)
