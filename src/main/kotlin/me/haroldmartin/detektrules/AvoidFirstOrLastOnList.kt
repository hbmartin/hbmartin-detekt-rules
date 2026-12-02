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
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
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
 * configurable via the `methods` option.
 *
 * <noncompliant>
 * val first = listOf(1, 2).first()
 * val initial = "name".first()
 * val heads = listOf(listOf(1)).map(List<Int>::first)
 * fun List<Int>.biggest() = max()
 * </noncompliant>
 *
 * <compliant>
 * val first = listOf(1, 2).firstOrNull()
 * val initial = "name".firstOrNull()
 * val heads = listOf(listOf(1)).map(List<Int>::firstOrNull)
 * fun List<Int>.biggest() = maxOrNull()
 * </compliant>
 */
@RequiresTypeResolution
class AvoidFirstOrLastOnList(config: Config) : Rule(config) {
    override val issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.Defect,
        description = "It is dangerous to call throwing accessors such as .first() or .last() on a collection, " +
            "sequence, array, or string since they throw an exception if no matching element is present. " +
            "Prefer the *OrNull variants, e.g. .firstOrNull() or .lastOrNull(), instead.",
        debt = Debt.FIVE_MINS,
    )

    @Configuration("accessor methods that throw when no element matches, each of which has an *OrNull equivalent")
    private val methods: List<String> by config(DEFAULT_THROWING_ACCESSORS)

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val name = expression.resolvedDescriptor(bindingContext)?.throwingAccessorName() ?: return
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
        val name = expression.resolvedDescriptor(bindingContext)?.throwingAccessorName() ?: return
        report(
            CodeSmell(
                issue = issue,
                entity = Entity.from(expression),
                message = "Use ::${name}OrNull instead of ::$name in `${expression.text}`",
            ),
        )
    }

    // The descriptor's name (rather than the call's text) also catches import aliases.
    private fun CallableDescriptor.throwingAccessorName(): String? = name.asString().takeIf { candidate ->
        this is FunctionDescriptor && candidate in methods &&
            isInPackage(STDLIB_ACCESSOR_PACKAGES) &&
            declaredReceiverType?.isOrExtendsAnyOf(RECEIVER_FQ_NAMES) == true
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
