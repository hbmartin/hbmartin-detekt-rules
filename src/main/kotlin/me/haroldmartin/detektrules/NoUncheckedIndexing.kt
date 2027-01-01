package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaCompoundArrayAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

/**
 * Reports reads from a `List`, an array, or a `CharSequence` (e.g. a `String`) at a constant index,
 * e.g. `args[0]`, since they throw `IndexOutOfBoundsException` when the collection is too short.
 * Prefer `getOrNull(index)`, or `firstOrNull()` for the first element, and handle the `null` case.
 * Indices computed at runtime, `Map` lookups, custom `get` operators, and writes are not reported,
 * nor are in-bounds indices into a string literal, a `const val`, or a local `val` or final property
 * with a default getter initialized with a constant string. Index `0` is also exempt on a receiver
 * that cannot be empty: the result of `split()` or `lines()`, a literal with elements such as
 * `listOf(a, b)`, the `entries` of an enum that has some, `ifEmpty { }` with such a default, or a
 * read-only `val` initialized with one of these. Explicit elements of a `listOf` also establish
 * a minimum size through `sorted`, `sortedBy`, `reversed` and `map`.
 *
 * Destructuring a `List` or an array reads constant indices too: `val (a, b) = parts` calls
 * `component1()` and `component2()`, which read indices `0` and `1`. It is reported once, for the
 * highest index that nothing shows to exist, and so is a `componentN()` call written out. `_` reads
 * nothing, and data classes, `Pair`, and `Map.Entry` declare their own `componentN()`.
 *
 * A read is not reported either when a size check that control has to pass first shows that the
 * index exists. The check can be an earlier operand of `&&` or `||`, as in
 * `xs.size == 2 && xs[1] > 0`, an enclosing `if` or `when` branch, or an earlier statement that
 * leaves the block otherwise, such as `if (xs.size < 2) return` or `require(xs.size >= 2)`. It has to
 * compare `size` or `length` with a constant, or call `isEmpty()`, `isNotEmpty()`, or a similar
 * function, on the same parameter, local `val`, or final `val` property, read by its bare name. The
 * receiver has to be an array, a `String`, or a read-only `List`, since anything else can shrink
 * after the check. A list from Java counts as read-only unless it is declared as a mutable type.
 * `lastIndex`, `indices`, and the `else` entry of a `when` with a subject are not recognized.
 *
 * `match.groupValues[0]` (and `component1()` / destructuring the first entry) is never reported, and
 * a higher group is not reported when the match comes straight from `find`, `matchEntire`, or
 * `matchAt` on a `Regex` whose constant pattern has that group, whether indexed or destructured. A
 * `Regex` built with `RegexOption.LITERAL` or `RegexOption.COMMENTS` is not trusted, since those
 * change what counts as a group.
 *
 * <noncompliant>
 * val command = args[0]
 * val initial = name[0]
 * val (key, value) = line.split("=")
 * </noncompliant>
 *
 * <compliant>
 * val command = args.firstOrNull()
 * val option = args.getOrNull(1)
 * val pair = if (args.size == 2) args[0] to args[1] else null
 * val parts = line.split("=")
 * if (parts.size != 2) return null
 * val (key, value) = parts
 * </compliant>
 */
class NoUncheckedIndexing(config: Config) :
    Rule(
        config,
        "Indexing a List, array, or CharSequence at a constant index throws " +
            "IndexOutOfBoundsException when it is too short. Prefer getOrNull(index) or firstOrNull() instead.",
    ),
    RequiresAnalysisApi {
    override fun visitArrayAccessExpression(expression: KtArrayAccessExpression) {
        super.visitArrayAccessExpression(expression)
        val index = analyzeWithSession(expression) { uncheckedConstantIndex(expression) } ?: return
        report(
            Finding(
                entity = Entity.from(expression),
                message = expression.suggestion(index),
            ),
        )
    }

    override fun visitDestructuringDeclaration(destructuringDeclaration: KtDestructuringDeclaration) {
        super.visitDestructuringDeclaration(destructuringDeclaration)
        val index = analyzeWithSession(destructuringDeclaration) { uncheckedComponent(destructuringDeclaration) }
            ?: return
        val entries = destructuringDeclaration.entries.joinToString(prefix = "(", postfix = ")") { it.name.orEmpty() }
        report(
            Finding(
                entity = Entity.from(destructuringDeclaration),
                message = "Destructuring `$entries` reads index $index, which throws when there are fewer " +
                    "elements. Check the size first or use .getOrNull($index)",
            ),
        )
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val index = analyzeWithSession(expression) { uncheckedComponentCall(expression) } ?: return
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Use .getOrNull($index) instead of .component${index + 1}() " +
                    "in `${expression.getQualifiedExpressionForSelectorOrThis().text}`",
            ),
        )
    }

    private fun KaSession.uncheckedConstantIndex(expression: KtArrayAccessExpression): Int? {
        val index = constantIndex(expression)
        val isUnchecked = index != null &&
            !isWritten(expression) &&
            isStdlibIndexedGet(expression) &&
            !hasInBoundsConstantString(expression, index) &&
            !hasKnownIndex(expression.arrayExpression, index) &&
            !isChecked(expression, index)
        return index.takeIf { isUnchecked }
    }

    // A size check on the receiver that control has to pass first, or a regular expression group that the pattern
    // is known to have.
    private fun KaSession.isChecked(expression: KtArrayAccessExpression, index: Int): Boolean =
        isProvenInBounds(access = expression, receiver = expression.arrayExpression, index = index) ||
            isKnownRegexGroup(expression.arrayExpression, index)

    // Literals, folded arithmetic, and `const val`s count as constant, but plain `val`s don't.
    private fun KaSession.constantIndex(expression: KtArrayAccessExpression): Int? =
        expression.indexExpressions.singleOrNull()?.let { KtPsiUtil.safeDeparenthesize(it).evaluate() }?.value as? Int

    // Matches the standard library `get` functions and their overrides, which excludes `Map` and custom operators.
    private fun KaSession.isStdlibIndexedGet(expression: KtArrayAccessExpression): Boolean {
        val function = expression.resolveToCall()?.successfulFunctionCallOrNull()?.symbol ?: return false
        return matchesOrOverrides(function, INDEXED_GET_FQ_NAMES)
    }

    private fun KaSession.hasInBoundsConstantString(expression: KtArrayAccessExpression, index: Int): Boolean {
        val receiver = KtPsiUtil.safeDeparenthesize(expression.arrayExpression ?: return false)
        val value = (receiver.evaluate() ?: definitionOf(receiver).evaluate())?.value as? String
        return value != null && index in value.indices
    }
}

// The highest index that a destructuring declaration reads from a list or an array with nothing to show that it
// exists. An entry named `_` reads nothing.
private fun KaSession.uncheckedComponent(declaration: KtDestructuringDeclaration): Int? {
    val source = declaration.initializer
    return declaration.entries.asSequence()
        .filterNot { it.name == UNDERSCORE }
        .mapNotNull { componentIndex(it.resolveToCall()?.successfulFunctionCallOrNull()?.symbol) }
        .filterNot { isComponentChecked(access = declaration, source = source, index = it) }
        .maxOrNull()
}

private fun KaSession.uncheckedComponentCall(call: KtCallExpression): Int? {
    val source = call.getQualifiedExpressionForSelector()?.receiverExpression
    return componentIndex(resolvedFunction(call))
        ?.takeUnless { isComponentChecked(access = call, source = source, index = it) }
}

private fun KaSession.isComponentChecked(access: KtElement, source: KtExpression?, index: Int): Boolean =
    hasKnownIndex(source, index) || isProvenInBounds(access = access, receiver = source, index = index) ||
        isKnownRegexGroup(source, index)

// `component1()` to `component5()` of a list or an array each read a fixed index. A data class, a `Pair`, and a
// `Map.Entry` have their own, which read a property.
private fun KaSession.componentIndex(function: KaFunctionSymbol?): Int? {
    val number = function?.fqNameString
        ?.takeIf { it.startsWith(COMPONENT_PREFIX) }
        ?.run { removePrefix(COMPONENT_PREFIX).toIntOrNull() }
    val isIndexed = function != null && declaredReceiverType(function)?.fqNameString in COMPONENT_RECEIVER_FQ_NAMES
    return number?.takeIf { isIndexed }?.minus(1)
}

private const val UNDERSCORE = "_"

private const val COMPONENT_PREFIX = "kotlin.collections.component"

private val COMPONENT_RECEIVER_FQ_NAMES = setOf(
    "kotlin.collections.List",
    "kotlin.Array",
    "kotlin.BooleanArray",
    "kotlin.ByteArray",
    "kotlin.CharArray",
    "kotlin.DoubleArray",
    "kotlin.FloatArray",
    "kotlin.IntArray",
    "kotlin.LongArray",
    "kotlin.ShortArray",
    "kotlin.UByteArray",
    "kotlin.UShortArray",
    "kotlin.UIntArray",
    "kotlin.ULongArray",
)

// Assignments and increments write through `set` rather than read through `get`, and so do augmented assignments,
// unless an `*Assign` operator such as `MutableList.plusAssign` mutates the element that `get` read.
private fun KaSession.isWritten(expression: KtArrayAccessExpression): Boolean {
    val access = generateSequence<KtExpression>(expression) { value ->
        value.outerValueWrapper()?.takeUnless { it is KtQualifiedExpression }
    }.lastOrNull() ?: expression
    return when (val parent = access.parent) {
        is KtBinaryExpression -> parent.left == access && isElementAssignment(parent)
        is KtUnaryExpression -> parent.operationToken in INCREMENTS
        else -> false
    }
}

private fun KaSession.isElementAssignment(assignment: KtBinaryExpression): Boolean = when (assignment.operationToken) {
    KtTokens.EQ -> true
    in KtTokens.AUGMENTED_ASSIGNMENTS -> isCompoundArrayAccess(assignment)
    else -> false
}

private fun KaSession.isCompoundArrayAccess(assignment: KtBinaryExpression): Boolean =
    assignment.resolveToCall()?.successfulCallOrNull<KaCompoundArrayAccessCall>() != null

private val INCREMENTS = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)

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

private fun KtArrayAccessExpression.suggestion(index: Int): String {
    val indexText = indexExpressions.singleOrNull()?.text ?: index.toString()
    return when {
        index < 0 -> "Index $indexText is always out of bounds in `$text`, did you mean .lastOrNull()?"
        index == 0 -> "Use .firstOrNull() or .getOrNull(0) instead of [0] in `$text`"
        else -> "Use .getOrNull($indexText) instead of [$indexText] in `$text`"
    }
}
