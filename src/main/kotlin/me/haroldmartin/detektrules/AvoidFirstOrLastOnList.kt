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
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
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
 * A call that throws only on an empty receiver (`first()` and `last()` without a predicate, `reduce`,
 * `max`, `min`, and their variants) is not reported when the receiver cannot be empty there:
 *
 * - a size check that control has to pass first shows an element, as in `if (xs.isNotEmpty()) xs.first()`
 *   or `require(days.isNotEmpty())` in an earlier statement. The check has to follow the rules that
 *   `NoUncheckedIndexing` describes: the same parameter, local `val`, or final `val` property, read
 *   by its bare name, and not a mutable collection;
 * - the receiver is a literal with elements such as `listOf(a, b)` or a non-empty constant string, the
 *   result of `split()` or `lines()`, the `entries` of an enum that has some, `ifEmpty { }` with such a
 *   default, or a read-only `val` initialized with one of these.
 *
 * `elementAt(0)` follows the same rules, and `elementAt` with another constant index follows the size
 * checks. `single()`, calls with a predicate, `firstNotNullOf`, calls on implicit receivers, and
 * callable references are always reported.
 *
 * <noncompliant>
 * val first = names.first()
 * val initial = name.first()
 * val heads = listOf(listOf(1)).map(List<Int>::first)
 * fun List<Int>.biggest() = max()
 * val longest = names.maxOf { it.length }
 * </noncompliant>
 *
 * <compliant>
 * val first = names.firstOrNull()
 * val initial = name.firstOrNull()
 * val heads = listOf(listOf(1)).map(List<Int>::firstOrNull)
 * fun List<Int>.biggest() = maxOrNull()
 * val longest = names.maxOfOrNull { it.length }
 * fun week(days: List<Day>): Day {
 *     require(days.isNotEmpty())
 *     return days.first()
 * }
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
        val name = analyzeWithSession(expression) {
            resolvedFunction(expression)?.let { throwingAccessorName(it) }?.takeUnless { hasElementFor(expression, it) }
        } ?: return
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

// Whether the receiver is known to hold the element that this accessor reads. Only the accessors that throw on an
// empty receiver and for no other reason can be judged, and only when the receiver is written out.
private fun KaSession.hasElementFor(call: KtCallExpression, name: String): Boolean {
    val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
    val index = when {
        name in EMPTY_ONLY_ACCESSORS -> 0
        name in ENDS && call.valueArguments.isEmpty() -> 0
        name == ELEMENT_AT -> constantIndex(call)
        else -> null
    }
    val isNonEmpty = index == 0 && isKnownNonEmpty(receiver)
    val isGuarded = index != null && isProvenInBounds(access = call, receiver = receiver, index = index)
    return isNonEmpty || isGuarded
}

private fun KaSession.constantIndex(call: KtCallExpression): Int? =
    call.valueArguments.singleOrNull()?.getArgumentExpression()?.let { KtPsiUtil.safeDeparenthesize(it).evaluate() }
        ?.value as? Int

private const val ELEMENT_AT = "elementAt"

// With a predicate, these throw when no element matches, however many there are.
private val ENDS = setOf("first", "last")

// Accessors that throw on an empty receiver and for no other reason, whatever arguments they take.
private val EMPTY_ONLY_ACCESSORS = setOf(
    "reduce",
    "reduceRight",
    "reduceIndexed",
    "reduceRightIndexed",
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
    "random",
)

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
