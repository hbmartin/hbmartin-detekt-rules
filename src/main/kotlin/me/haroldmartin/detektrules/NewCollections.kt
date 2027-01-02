package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.parents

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

private fun KaSession.isNewReceiver(call: KtCallExpression, depth: Int): Boolean {
    val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
    val block = call.valueArguments.singleOrNull()?.functionValue()
    return receiver != null && block != null && isNewCollection(receiver, depth + 1) && !handsOnReceiver(block)
}

// The block of `apply` or `also` can hand the collection on, and then it is shared: `also { cache = it }` gives away
// the collection, `also { cache = it.subList(0, 2) }` a view that changes it, and `also { onReset { it.clear() } }` a
// lambda that does. So does a function reference in place of the block. Reading and changing it there keeps it new.
private fun KaSession.handsOnReceiver(block: KtFunction): Boolean {
    val expressions = block.collectDescendantsOfType<KtExpression>()
    val named = expressions.filter { isValueOf(it, block) }.map { it.receivingCall }
    val unnamed = expressions.filter { it.isCallOrVariable && implicitReceiverOf(it)?.psi == block }
    return (named + unnamed).any { it == null || !keepsReceiver(it) || !runsWithin(it, block) }
}

// Whether the expression is `it`, or the name in its place, or `this` of the block.
private fun KaSession.isValueOf(expression: KtExpression, block: KtFunction): Boolean = when (expression) {
    is KtNameReferenceExpression -> resolvedVariable(expression)?.run { containingDeclaration?.psi } == block
    is KtThisExpression -> thisReceiverOwner(expression)?.psi == block
    else -> false
}

// The call, read, or operator that uses the expression as its receiver.
private val KtExpression.receivingCall: KtExpression?
    get() = when (val user = parent) {
        is KtQualifiedExpression -> user.takeIf { it.receiverExpression == this }
        is KtArrayAccessExpression -> user.takeIf { it.arrayExpression == this }
        is KtBinaryExpression -> user.takeIf { it.left == this && it.operationToken in CHANGING_OPERATORS }
        else -> null
    }

// A call or the name of a variable. The name of the function in a call is no use of its own.
private val KtExpression.isCallOrVariable: Boolean
    get() {
        val isCallee = (parent as? KtCallExpression)?.calleeExpression == this
        return !isCallee && (this is KtCallExpression || this is KtNameReferenceExpression)
    }

// Only the functions and properties of the standard collections are known not to store their receiver. The result of
// one can still be the receiver itself, as for `onEach { }`, or a view of it, as for `subList()` and `iterator()`.
private fun KaSession.keepsReceiver(call: KtExpression): Boolean {
    val callable = resolvedCallableOf(call)?.takeIf { it.isInPackage(COLLECTION_PACKAGES) }
    val isView = call.expressionType?.let { isOrExtendsAnyOf(it, VIEW_FQ_NAMES) } == true
    return callable != null && (!isView || givesElement(callable))
}

// Whether the declared result is an element of the receiver, as for `first()`, `get()`, and `removeAt()`. In a list of
// lists that is a collection too, but not the one that holds it.
private fun KaSession.givesElement(callable: KaCallableSymbol): Boolean {
    val declared = callable.fakeOverrideOriginal
    val receiver = declaredReceiverType(declared)
    val elements = (receiver?.unwrap() as? KaClassType)?.typeArguments.orEmpty().mapNotNull { it.type?.typeParameter }
    return declared.returnType.typeParameter in elements
}

private val KaType.typeParameter: KaTypeParameterSymbol?
    get() = (unwrap() as? KaTypeParameterType)?.symbol

// Whether the code runs before the block returns, and not later from a lambda, a local function, or an object there.
private fun KaSession.runsWithin(code: KtExpression, block: KtFunction): Boolean = code.parents
    .takeWhile { it != block }
    .filterIsInstance<KtDeclarationWithBody>()
    .all { around -> (around.parent as? KtLambdaExpression)?.let { isConfinedCallback(it) } == true }

// The constructors in these packages copy what they are given. One of a class elsewhere can wrap it instead.
private fun isCollectionConstructor(call: KaFunctionCall<*>): Boolean =
    (call.symbol as? KaConstructorSymbol)?.containingClassId?.run { packageFqName.asString() } in COLLECTION_PACKAGES

// `mapTo`, `filterTo`, `toCollection`, and the like give back the collection that they are told to fill.
private fun KaSession.hasNewDestination(call: KaFunctionCall<*>, depth: Int): Boolean =
    call.takeIf { it.symbol.isInPackage(FILLING_PACKAGES) }?.argumentFor(DESTINATION_PARAMETER)
        ?.let { isNewCollection(KtPsiUtil.safeDeparenthesize(it), depth + 1) } == true

private const val DESTINATION_PARAMETER = "destination"

private const val MAX_CALL_DEPTH = 8

private val CHANGING_OPERATORS = setOf(KtTokens.PLUSEQ, KtTokens.MINUSEQ)

private val COLLECTION_PACKAGES = setOf("java.util", "kotlin.collections")

private val FILLING_PACKAGES = setOf("kotlin.collections", "kotlin.sequences", "kotlin.text")

private val VIEW_FQ_NAMES = setOf(
    "kotlin.collections.Iterable",
    "kotlin.collections.Iterator",
    "kotlin.sequences.Sequence",
)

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
