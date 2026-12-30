package me.haroldmartin.detektrules

import com.intellij.psi.tree.IElementType
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil

// Whether a dominating size check proves `index` is within bounds where the access is evaluated. Only a stable
// reference whose effective (smart-cast) type has fixed size counts, since anything else can shrink after the check.
internal fun KaSession.isProvenInBounds(access: KtElement, receiver: KtExpression?, index: Int): Boolean {
    val target = receiver?.takeIf { index >= 0 }
        ?.let { stableReference(it) }
        ?.takeIf { hasFixedSize(effectiveTypeOf(receiver, it.variable.returnType)) }
        ?: return false
    val conditions = dominatingConditions(access).toList()
    val minimums = conditions.asSequence().map { minimumSize(it, target) } +
        dominatingSubjects(access).map { minimumSize(it, target) }
    val isGuarded = minimums.any { index < it }
    val isMutableByCheck = isGuarded && isCheckedAsAnyOf(
        element = access,
        target = target,
        fqNames = MUTABLE_COLLECTION_FQ_NAMES,
        conditions = conditions,
    )
    return isGuarded && !isMutableByCheck
}

// An array never changes size, and neither does a `String`. A read-only list is trusted not to, as elsewhere in
// Kotlin, while a `MutableList` or a `CharSequence` such as `StringBuilder` can shrink after the check. A value of
// type `T` that is checked to be a `String` has the type `T & String`, so the whole type is searched for `String`.
internal fun KaSession.hasFixedSize(type: KaType): Boolean = when {
    declaredIsOrExtendsAnyOf(type, MUTABLE_COLLECTION_FQ_NAMES) -> false
    declaredIsOrExtendsAnyOf(type, STRING_FQ_NAMES) -> true
    else -> !declaredIsOrExtendsAnyOf(type, CHAR_SEQUENCE_FQ_NAMES)
}

// Whether a dominating check shows the value behind a stable name to be a mutable collection where `access` reads
// it, which the type of the name does not always say there.
internal fun KaSession.isCheckedAsMutable(access: KtElement, receiver: KtExpression): Boolean =
    stableReference(receiver)?.let { target ->
        isCheckedAsAnyOf(
            element = access,
            target = target,
            fqNames = MUTABLE_COLLECTION_FQ_NAMES,
            conditions = dominatingConditions(access).toList(),
        )
    } == true

private fun KaSession.minimumSize(known: KnownCondition, target: StableReference): Int =
    when (val expression = known.expression) {
        is KtBinaryExpression -> comparedMinimum(expression, known.isMet, target)
        is KtDotQualifiedExpression -> nonEmptyMinimum(expression, known.isMet, target)
        else -> 0
    }

// `when (xs.size) { 2, 3 -> ... }` shows the smaller of the sizes its entry lists.
private fun KaSession.minimumSize(known: KnownSubject, target: StableReference): Int {
    val sizes = known.candidates.map { constantInt(it) }
    val isAboutTarget = null !in sizes && isSizeOf(known.subject, target)
    return sizes.filterNotNull().minOrNull()?.takeIf { isAboutTarget } ?: 0
}

// `xs.size >= 2` and `2 <= xs.size` both show two elements when they are met, and `xs.size < 2` when it is not.
private fun KaSession.comparedMinimum(comparison: KtBinaryExpression, isMet: Boolean, target: StableReference): Int {
    val token = comparison.operationToken
    val isSizeOnLeft = isSizeOf(comparison.left, target)
    val isSizeOnRight = !isSizeOnLeft && isSizeOf(comparison.right, target)
    val written = if (isSizeOnLeft) token else MIRRORED_COMPARISONS[token].takeIf { isSizeOnRight }
    val bound = constantInt(if (isSizeOnLeft) comparison.right else comparison.left)
    val operator = if (isMet) written else NEGATED_COMPARISONS[written]
    return bound?.let { minimumFor(operator, it) } ?: 0
}

private fun minimumFor(operator: IElementType?, bound: Int): Int = when (operator) {
    KtTokens.EQEQ, KtTokens.GTEQ -> bound
    KtTokens.GT -> if (bound == Int.MAX_VALUE) Int.MAX_VALUE else bound + 1
    KtTokens.EXCLEQ -> if (bound == 0) 1 else 0
    else -> 0
}

// `xs.isNotEmpty()` when it is met and `xs.isEmpty()` when it is not both show one element.
private fun KaSession.nonEmptyMinimum(check: KtDotQualifiedExpression, isMet: Boolean, target: StableReference): Int {
    val function = (check.selectorExpression as? KtCallExpression)?.let { resolvedFunction(it) }
    val names = if (isMet) NON_EMPTY_CHECK_FQ_NAMES else EMPTY_CHECK_FQ_NAMES
    val isCheck = function != null && matchesOrOverrides(function, names)
    return if (isCheck && stableReference(check.receiverExpression) == target) 1 else 0
}

private fun KaSession.isSizeOf(expression: KtExpression?, target: StableReference): Boolean {
    val read = expression?.let(KtPsiUtil::safeDeparenthesize) as? KtDotQualifiedExpression
    val property = resolvedVariable(read?.selectorExpression)
    val isSize = read != null && property != null && matchesOrOverrides(property, SIZE_FQ_NAMES)
    return isSize && stableReference(read.receiverExpression) == target
}

private fun KaSession.constantInt(expression: KtExpression?): Int? =
    expression?.let { KtPsiUtil.safeDeparenthesize(it).evaluate() }?.value as? Int

private val MUTABLE_COLLECTION_FQ_NAMES = setOf(
    "kotlin.collections.MutableCollection",
    "kotlin.collections.MutableList",
)

private val STRING_FQ_NAMES = setOf("kotlin.String")

private val CHAR_SEQUENCE_FQ_NAMES = setOf("kotlin.CharSequence")

// Unsigned arrays (`UByteArray`, `UShortArray`, `UIntArray`, `ULongArray`) implement `Collection`, so their `size`
// overrides `kotlin.collections.Collection.size` and is matched automatically.
private val SIZE_FQ_NAMES = setOf(
    "kotlin.collections.Collection.size",
    "kotlin.CharSequence.length",
    "kotlin.Array.size",
    "kotlin.BooleanArray.size",
    "kotlin.ByteArray.size",
    "kotlin.CharArray.size",
    "kotlin.DoubleArray.size",
    "kotlin.FloatArray.size",
    "kotlin.IntArray.size",
    "kotlin.LongArray.size",
    "kotlin.ShortArray.size",
)

// Functions that return true only for a receiver with no elements. A blank string can have characters, but a
// string that is not blank has at least one.
private val EMPTY_CHECK_FQ_NAMES = setOf(
    "kotlin.collections.Collection.isEmpty",
    "kotlin.collections.isEmpty",
    "kotlin.collections.isNullOrEmpty",
    "kotlin.text.isEmpty",
    "kotlin.text.isNullOrEmpty",
    "kotlin.text.isBlank",
    "kotlin.text.isNullOrBlank",
)

private val NON_EMPTY_CHECK_FQ_NAMES = setOf(
    "kotlin.collections.isNotEmpty",
    "kotlin.text.isNotEmpty",
    "kotlin.text.isNotBlank",
)

// The same comparison with its operands swapped.
private val MIRRORED_COMPARISONS: Map<IElementType, IElementType> = mapOf(
    KtTokens.EQEQ to KtTokens.EQEQ,
    KtTokens.EXCLEQ to KtTokens.EXCLEQ,
    KtTokens.LT to KtTokens.GT,
    KtTokens.GT to KtTokens.LT,
    KtTokens.LTEQ to KtTokens.GTEQ,
    KtTokens.GTEQ to KtTokens.LTEQ,
)

// The comparison that is met exactly when the given one is not.
private val NEGATED_COMPARISONS: Map<IElementType, IElementType> = mapOf(
    KtTokens.EQEQ to KtTokens.EXCLEQ,
    KtTokens.EXCLEQ to KtTokens.EQEQ,
    KtTokens.LT to KtTokens.GTEQ,
    KtTokens.GTEQ to KtTokens.LT,
    KtTokens.GT to KtTokens.LTEQ,
    KtTokens.LTEQ to KtTokens.GT,
)
