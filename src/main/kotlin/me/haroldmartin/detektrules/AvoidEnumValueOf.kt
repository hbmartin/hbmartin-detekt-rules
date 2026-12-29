package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

/**
 * Reports looking an enum entry up by name with `valueOf`, which throws `IllegalArgumentException`
 * when no entry has that name. The name usually comes from outside the program, such as a file, a
 * request, or a database row, so a missing entry is an ordinary case to handle. Prefer
 * `entries.firstOrNull { it.name == name }`.
 *
 * The rule finds `valueOf` on Kotlin and Java enum classes, `enumValueOf<T>(name)`, and
 * `java.lang.Enum.valueOf(type, name)`, as calls and as callable references such as
 * `names.map(Color::valueOf)`. Other functions named `valueOf`, such as `BigInteger.valueOf` or an
 * overload that a Java enum declares for a number, are not reported.
 *
 * <noncompliant>
 * val color = Color.valueOf(name)
 * val level = enumValueOf<Level>(name)
 * </noncompliant>
 *
 * <compliant>
 * val color = Color.entries.firstOrNull { it.name == name } ?: Color.DEFAULT
 * val level = enumEntries<Level>().firstOrNull { it.name == name }
 * </compliant>
 */
class AvoidEnumValueOf(config: Config) :
    Rule(
        config,
        "Enum valueOf and enumValueOf throw IllegalArgumentException when no entry has the given name. " +
            "Prefer entries.firstOrNull { it.name == name }.",
    ),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val isLookup = analyzeWithSession(expression) { resolvedFunction(expression)?.let { isEnumLookup(it) } == true }
        if (isLookup) reportLookup(expression, expression.getQualifiedExpressionForSelectorOrThis().text)
    }

    override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
        super.visitCallableReferenceExpression(expression)
        val isLookup = analyzeWithSession(expression) { resolvedCallable(expression)?.let { isEnumLookup(it) } == true }
        if (isLookup) reportLookup(expression, expression.text)
    }

    private fun reportLookup(expression: KtExpression, text: String) {
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Use entries.firstOrNull { it.name == name } instead of `$text`, " +
                    "which throws when no entry has that name",
            ),
        )
    }
}

// The compiler gives every enum class a static `valueOf(String)`, and Java enums have the same method. An enum
// from Java can declare other overloads, such as a lookup by number or `valueOf(String...)`, and those are left alone.
private fun KaSession.isEnumLookup(callable: KaCallableSymbol): Boolean {
    val owner = (callable as? KaNamedFunctionSymbol)
        ?.takeIf { it.isStatic && it.name.asString() == VALUE_OF && it.hasOneStringParameter }
        ?.containingDeclaration as? KaClassSymbol
    return callable.fqNameString in LOOKUP_FQ_NAMES || owner?.classKind == KaClassKind.ENUM_CLASS
}

private val KaNamedFunctionSymbol.hasOneStringParameter: Boolean
    get() = valueParameters.singleOrNull()?.run { !isVararg && returnType.fqNameString == STRING_FQ_NAME } == true

private const val VALUE_OF = "valueOf"

private const val STRING_FQ_NAME = "kotlin.String"

private val LOOKUP_FQ_NAMES = setOf("kotlin.enumValueOf", "java.lang.Enum.valueOf")
