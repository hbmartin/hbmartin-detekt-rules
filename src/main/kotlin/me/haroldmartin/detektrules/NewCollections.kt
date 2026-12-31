package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

// Whether the expression makes a mutable collection that nothing else holds yet, so that only the name it is given
// can change it: `mutableListOf()`, `source.toMutableList()`, `source.mapTo(mutableListOf()) { }`, a constructor such
// as `ArrayDeque(source)`, or `apply { }` or `also { }` on one of these.
internal fun KaSession.isNewCollection(expression: KtExpression, depth: Int = 0): Boolean {
    val call = if (depth < MAX_CALL_DEPTH) expression.valueCall() else null
    val resolved = call?.let { resolvedFunctionCall(it) }
    val name = resolved?.run { symbol.fqNameString }
    return when {
        call == null || resolved == null -> false
        name in NEW_COLLECTION_FQ_NAMES -> true
        name in RECEIVER_RESULT_FQ_NAMES -> isNewReceiver(call, depth)
        else -> isCollectionConstructor(resolved) || hasNewDestination(resolved, depth)
    }
}

// The block of `apply` or `also` can hand the collection on, as `also { cache = it }` does, and then it is shared. So
// does a function reference in place of the block. Reading and changing it there keeps it new.
private fun KaSession.isNewReceiver(call: KtCallExpression, depth: Int): Boolean {
    val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
    val block = call.valueArguments.singleOrNull()?.functionValue()
    return receiver != null && block != null && isNewCollection(receiver, depth + 1) && !handsOnReceiver(block)
}

private fun KaSession.handsOnReceiver(block: KtFunction): Boolean = block.collectDescendantsOfType<KtExpression>()
    .filter { isValueOf(it, block) }
    .any { !it.isReadOrChanged }

// Whether the expression is `it`, or the name in its place, or `this` of the block.
private fun KaSession.isValueOf(expression: KtExpression, block: KtFunction): Boolean = when (expression) {
    is KtNameReferenceExpression -> resolvedVariable(expression)?.run { containingDeclaration?.psi } == block
    is KtThisExpression -> thisReceiverOwner(expression)?.psi == block
    else -> false
}

private val KtExpression.isReadOrChanged: Boolean
    get() = when (val user = parent) {
        is KtQualifiedExpression -> user.receiverExpression == this
        is KtArrayAccessExpression -> user.arrayExpression == this
        is KtBinaryExpression -> user.left == this && user.operationToken in CHANGING_OPERATORS
        else -> false
    }

// The constructors in these packages copy what they are given. One of a class elsewhere can wrap it instead.
private fun isCollectionConstructor(call: KaFunctionCall<*>): Boolean =
    (call.symbol as? KaConstructorSymbol)?.containingClassId?.run { packageFqName.asString() } in COPYING_PACKAGES

// `mapTo`, `filterTo`, `toCollection`, and the like give back the collection that they are told to fill.
private fun KaSession.hasNewDestination(call: KaFunctionCall<*>, depth: Int): Boolean =
    call.takeIf { it.symbol.isInPackage(FILLING_PACKAGES) }?.argumentFor(DESTINATION_PARAMETER)
        ?.let { isNewCollection(KtPsiUtil.safeDeparenthesize(it), depth + 1) } == true

private const val DESTINATION_PARAMETER = "destination"

private const val MAX_CALL_DEPTH = 8

private val CHANGING_OPERATORS = setOf(KtTokens.PLUSEQ, KtTokens.MINUSEQ)

private val COPYING_PACKAGES = setOf("java.util", "kotlin.collections")

private val FILLING_PACKAGES = setOf("kotlin.collections", "kotlin.sequences", "kotlin.text")

private val RECEIVER_RESULT_FQ_NAMES = setOf("kotlin.also", "kotlin.apply")

private val NEW_COLLECTION_FQ_NAMES = setOf(
    "kotlin.collections.MutableList",
    "kotlin.collections.arrayListOf",
    "kotlin.collections.hashSetOf",
    "kotlin.collections.linkedSetOf",
    "kotlin.collections.mutableListOf",
    "kotlin.collections.mutableSetOf",
    "kotlin.collections.sortedSetOf",
    "kotlin.collections.toHashSet",
    "kotlin.collections.toMutableList",
    "kotlin.collections.toMutableSet",
    "kotlin.collections.toSortedSet",
    "kotlin.sequences.toHashSet",
    "kotlin.sequences.toMutableList",
    "kotlin.sequences.toMutableSet",
    "kotlin.sequences.toSortedSet",
    "kotlin.text.toHashSet",
    "kotlin.text.toMutableList",
    "kotlin.text.toSortedSet",
)
