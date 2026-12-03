package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import io.gitlab.arturbosch.detekt.api.internal.RequiresTypeResolution
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.constants.evaluate.ConstantExpressionEvaluator
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.source.getPsi
import org.jetbrains.kotlin.types.TypeUtils

/**
 * Reports reads from a `List`, an array, or a `CharSequence` (e.g. a `String`) at a constant index,
 * e.g. `args[0]`, since they throw `IndexOutOfBoundsException` when the collection is too short.
 * Prefer `getOrNull(index)`, or `firstOrNull()` for the first element, and handle the `null` case.
 * Indices computed at runtime, `Map` lookups, custom `get` operators, and writes are not reported,
 * nor are in-bounds indices into a string literal, a `const val`, or a local `val` or final property
 * with a default getter initialized with a constant string. Index `0` on the result of `split()` or
 * `lines()` is also exempt because these calls always return at least one element.
 *
 * <noncompliant>
 * val command = args[0]
 * val initial = name[0]
 * </noncompliant>
 *
 * <compliant>
 * val command = args.firstOrNull()
 * val option = args.getOrNull(1)
 * </compliant>
 */
@RequiresTypeResolution
class NoUncheckedIndexing(config: Config) : Rule(config) {
    override val issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.Defect,
        description = "Indexing a List, array, or CharSequence at a constant index throws " +
            "IndexOutOfBoundsException when it is too short. Prefer getOrNull(index) or firstOrNull() instead.",
        debt = Debt.FIVE_MINS,
    )

    override fun visitArrayAccessExpression(expression: KtArrayAccessExpression) {
        super.visitArrayAccessExpression(expression)
        val index = expression.constantIndex() ?: return
        if (expression.isUncheckedRead(index)) {
            report(
                CodeSmell(
                    issue = issue,
                    entity = Entity.from(expression),
                    message = expression.suggestion(index),
                ),
            )
        }
    }

    // Literals, folded arithmetic, and `const val`s count as constant, but plain `val`s don't.
    private fun KtArrayAccessExpression.constantIndex(): Int? = indexExpressions.singleOrNull()
        ?.let { ConstantExpressionEvaluator.getConstant(KtPsiUtil.safeDeparenthesize(it), bindingContext) }
        ?.takeUnless { it.usesNonConstValAsConstant }
        ?.getValue(TypeUtils.NO_EXPECTED_TYPE) as? Int

    private fun KtArrayAccessExpression.isUncheckedRead(index: Int): Boolean =
        bindingContext[BindingContext.INDEXED_LVALUE_SET, this] == null &&
            isStdlibIndexedGet() &&
            !hasInBoundsConstantString(index) &&
            !(index == 0 && isOnNonEmptyResult())

    // Matches the standard library `get` functions and their overrides, which excludes `Map` and custom operators.
    private fun KtArrayAccessExpression.isStdlibIndexedGet(): Boolean =
        bindingContext[BindingContext.INDEXED_LVALUE_GET, this]
            ?.run { resultingDescriptor.matchesOrOverrides(INDEXED_GET_FQ_NAMES) } == true

    private fun KtArrayAccessExpression.hasInBoundsConstantString(index: Int): Boolean {
        val receiver = KtPsiUtil.safeDeparenthesize(arrayExpression ?: return false)
        val value = ConstantExpressionEvaluator.getConstant(receiver, bindingContext)
            ?.takeIf { !it.usesNonConstValAsConstant || receiver.isStableConstantVal() }
            ?.getValue(TypeUtils.NO_EXPECTED_TYPE) as? String
        return value != null && index in value.indices
    }

    // A plain `val` holds its initializer unless a custom getter replaces it (the evaluator already skips
    // overridable properties), so it counts when it is local or uses the default getter and its initializer is
    // a literal or `const val`. A val copied from another plain val doesn't count, since that one could have a getter.
    private fun KtExpression.isStableConstantVal(): Boolean {
        val variable = getResolvedCall(bindingContext)?.resultingDescriptor as? VariableDescriptor
        val hasDefaultGetter = (variable as? PropertyDescriptor)?.getter?.isDefault != false
        val initializer = (variable?.run { source.getPsi() } as? KtProperty)?.initializer
        val initialValue = initializer?.let { ConstantExpressionEvaluator.getConstant(it, bindingContext) }
        return hasDefaultGetter && initialValue?.usesNonConstValAsConstant == false
    }

    private fun KtArrayAccessExpression.isOnNonEmptyResult(): Boolean = arrayExpression
        ?.let { KtPsiUtil.safeDeparenthesize(it).getResolvedCall(bindingContext) }
        ?.run { resultingDescriptor.fqNameSafe.asString() } in NON_EMPTY_RESULT_FQ_NAMES
}

private val INDEXED_GET_FQ_NAMES = setOf(
    "kotlin.collections.List.get",
    "kotlin.CharSequence.get",
    "kotlin.Array.get",
    "kotlin.BooleanArray.get",
    "kotlin.ByteArray.get",
    "kotlin.CharArray.get",
    "kotlin.DoubleArray.get",
    "kotlin.FloatArray.get",
    "kotlin.IntArray.get",
    "kotlin.LongArray.get",
    "kotlin.ShortArray.get",
    "kotlin.UByteArray.get",
    "kotlin.UShortArray.get",
    "kotlin.UIntArray.get",
    "kotlin.ULongArray.get",
)

// Functions whose result always has at least one element.
private val NON_EMPTY_RESULT_FQ_NAMES = setOf(
    "kotlin.text.split",
    "kotlin.text.Regex.split",
    "kotlin.text.lines",
)

private fun KtArrayAccessExpression.suggestion(index: Int): String {
    val indexText = indexExpressions.singleOrNull()?.text ?: index.toString()
    return when {
        index < 0 -> "Index $indexText is always out of bounds in `$text`, did you mean .lastOrNull()?"
        index == 0 -> "Use .firstOrNull() or .getOrNull(0) instead of [0] in `$text`"
        else -> "Use .getOrNull($indexText) instead of [$indexText] in `$text`"
    }
}
