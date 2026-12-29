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
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

/**
 * Reports calls to standard library accessors such as `first()`, `last()`, or `single()` on an
 * `Iterable` (e.g. a `List`, a `Set`, or a map's `keys`/`values`), a `Sequence`, an array, a range,
 * or a `CharSequence`, since they throw an exception when no matching element is present. Prefer
 * the `*OrNull` counterparts, which return `null` instead of throwing. Calls are found whether the
 * receiver is explicit, a safe call, or implicit (e.g. inside `with(list) { }` or an extension
 * function), as are bound and unbound callable references such as `List<Int>::first`. Same-named
 * functions outside the standard library are not reported. The set of forbidden accessors is
 * configurable via the `methods` option. `random` is not a default, since it would report
 * `(1..6).random()`.
 *
 * <noncompliant>
 * val first = listOf(1, 2).first()
 * val initial = "name".first()
 * val heads = listOf(listOf(1)).map(List<Int>::first)
 * fun List<Int>.biggest() = max()
 * val longest = names.maxOf { it.length }
 * </noncompliant>
 *
 * <compliant>
 * val first = listOf(1, 2).firstOrNull()
 * val initial = "name".firstOrNull()
 * val heads = listOf(listOf(1)).map(List<Int>::firstOrNull)
 * fun List<Int>.biggest() = maxOrNull()
 * val longest = names.maxOfOrNull { it.length }
 * </compliant>
 */
class AvoidFirstOrLastOnList(config: Config) :
    Rule(
        config,
        "It is dangerous to call throwing accessors such as .first() or .last() on a collection, " +
            "sequence, array, or string since they throw an exception if no matching element is present. " +
            "Prefer the *OrNull variants, e.g. .firstOrNull() or .lastOrNull(), instead.",
    ),
    RequiresAnalysisApi {
    @Configuration("accessor methods that throw when no element matches, each of which has an *OrNull equivalent")
    private val methods: List<String> by config(DEFAULT_THROWING_ACCESSORS)

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val name =
            analyzeWithSession(expression) { resolvedFunction(expression)?.let { throwingAccessorName(it) } } ?: return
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
            analyzeWithSession(expression) { resolvedCallable(expression)?.let { throwingAccessorName(it) } } ?: return
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Use ::${name}OrNull instead of ::$name in `${expression.text}`",
            ),
        )
    }

    // The symbol's name (rather than the call's text) also catches import aliases.
    private fun KaSession.throwingAccessorName(callable: KaCallableSymbol): String? {
        val id = callable.callableId ?: return null
        val candidate = id.callableName.asString()
        val isMatch = callable is KaNamedFunctionSymbol && candidate in methods &&
            callable.isInPackage(STDLIB_ACCESSOR_PACKAGES) &&
            declaredReceiverType(callable)?.let { isOrExtendsAnyOf(it, RECEIVER_FQ_NAMES) } == true
        return candidate.takeIf { isMatch }
    }
}

private val DEFAULT_THROWING_ACCESSORS = listOf(
    "first",
    "last",
    "single",
    "elementAt",
    "reduce",
    "reduceRight",
    "max",
    "min",
    "maxBy",
    "minBy",
    "maxWith",
    "minWith",
    "maxOf",
    "minOf",
    "maxOfWith",
    "minOfWith",
    "firstNotNullOf",
    "reduceIndexed",
    "reduceRightIndexed",
)

private val STDLIB_ACCESSOR_PACKAGES = setOf(
    "kotlin.collections",
    "kotlin.sequences",
    "kotlin.text",
    "kotlin.ranges",
)

private val RECEIVER_FQ_NAMES = setOf(
    "kotlin.collections.Iterable",
    "kotlin.collections.List",
    "kotlin.sequences.Sequence",
    "kotlin.CharSequence",
    "kotlin.Array",
    "kotlin.BooleanArray",
    "kotlin.ByteArray",
    "kotlin.CharArray",
    "kotlin.DoubleArray",
    "kotlin.FloatArray",
    "kotlin.IntArray",
    "kotlin.LongArray",
    "kotlin.ShortArray",
)
