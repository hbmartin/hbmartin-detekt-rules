package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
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
class AvoidToIntOrThrowingConversions(config: Config) :
    Rule(
        config,
        "String conversions such as .toInt() throw NumberFormatException on malformed input. " +
            "Prefer the *OrNull variants, e.g. .toIntOrNull(), instead.",
    ),
    RequiresAnalysisApi {
    @Configuration("String conversion methods that throw, each of which has an *OrNull equivalent")
    private val methods: List<String> by config(DEFAULT_THROWING_CONVERSIONS)

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val name =
            analyzeWithSession(expression) { resolvedFunction(expression)?.let { throwingConversionName(it) } }
                ?: return
        val hint = expression.argumentsHint
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Use .${name}OrNull$hint instead of .$name$hint " +
                    "in `${expression.getQualifiedExpressionForSelectorOrThis().text}`",
            ),
        )
    }

    override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
        super.visitCallableReferenceExpression(expression)
        val name =
            analyzeWithSession(expression) { resolvedCallable(expression)?.let { throwingConversionName(it) } }
                ?: return
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Use ::${name}OrNull instead of ::$name in `${expression.text}`",
            ),
        )
    }

    // Numeric conversions such as `Double.toInt()` live in the `kotlin` package and never throw.
    private fun KaSession.throwingConversionName(callable: KaCallableSymbol): String? {
        val id = callable.callableId ?: return null
        val candidate = id.callableName.asString()
        val isMatch = candidate in methods &&
            callable.isInPackage(STDLIB_TEXT_PACKAGES) &&
            declaredReceiverType(callable)?.fqNameString == "kotlin.String"
        return candidate.takeIf { isMatch }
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
