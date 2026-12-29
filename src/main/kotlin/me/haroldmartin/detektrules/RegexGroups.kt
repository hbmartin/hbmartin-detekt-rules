package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import java.util.regex.Pattern

// Whether the access reads a group that a regular expression match is known to have: group 0, which is the whole
// match, or a group that the constant pattern of the regular expression declares. `groupValues` holds an entry for
// every group of the pattern, with an empty string for a group that took no part in the match.
internal fun KaSession.isKnownRegexGroup(access: KtArrayAccessExpression, index: Int): Boolean {
    val groups = access.arrayExpression?.let(KtPsiUtil::safeDeparenthesize) as? KtQualifiedExpression
    val property = groups?.selectorExpression?.let { resolvedCallableOf(it) }
    val isGroupValues = groups != null && property != null && matchesOrOverrides(property, GROUP_VALUES_FQ_NAMES)
    val known = if (isGroupValues && index > 0) knownGroupCount(groups.receiverExpression) else null
    return isGroupValues && index in 0..(known ?: 0)
}

// The number of groups in the pattern behind a match, when the match comes straight from a matching call on a
// regular expression with a constant pattern. A match passed in, or produced inside a lambda, is not traced.
private fun KaSession.knownGroupCount(match: KtExpression?): Int? {
    val source = definition(match) as? KtQualifiedExpression
    val function = (source?.selectorExpression as? KtCallExpression)?.let { resolvedFunction(it) }
    val isMatchCall = function?.fqNameString in MATCH_FQ_NAMES
    return source?.receiverExpression?.takeIf { isMatchCall }?.let { constantPattern(it) }?.let(::groupCount)
}

// The pattern of a regular expression written as `Regex("...")` or `"...".toRegex()`, there or in a stable `val`.
// A regular expression built with options is left alone, since `RegexOption.LITERAL` removes every group.
private fun KaSession.constantPattern(regex: KtExpression): String? {
    val source = definition(regex)
    val qualified = source as? KtQualifiedExpression
    val call = (qualified?.selectorExpression ?: source) as? KtCallExpression
    val function = call?.let { resolvedFunction(it) }
    val arguments = call?.valueArguments.orEmpty()
    val pattern = when {
        function?.isRegexConstructor == true -> arguments.singleOrNull()?.getArgumentExpression()
        function?.fqNameString == TO_REGEX_FQ_NAME && arguments.isEmpty() -> qualified?.receiverExpression
        else -> null
    }
    return pattern?.let { KtPsiUtil.safeDeparenthesize(it).evaluate() }?.value as? String
}

// The expression that a stable `val` was initialized with, or the expression itself when it is not such a name.
private fun KaSession.definition(expression: KtExpression?): KtExpression? {
    val written = expression?.let { withoutNullChecks(it) }
    val reference = (written as? KtQualifiedExpression)?.selectorExpression ?: written
    val variable = resolvedVariable(reference)?.takeIf { it.isStableVal }
    val initializer = (variable?.psi as? KtProperty)?.initializer
    return (initializer ?: written)?.let { withoutNullChecks(it) }
}

// `match!!` and `match ?: return` yield the match itself wherever the code goes on.
private tailrec fun KaSession.withoutNullChecks(expression: KtExpression): KtExpression {
    val plain = KtPsiUtil.safeDeparenthesize(expression)
    val isElvis = plain is KtBinaryExpression && plain.operationToken == KtTokens.ELVIS
    val inner = when {
        plain is KtPostfixExpression && plain.operationToken == KtTokens.EXCLEXCL -> plain.baseExpression
        plain is KtBinaryExpression && isElvis && alwaysExits(plain.right) -> plain.left
        else -> null
    }
    return if (inner == null) plain else withoutNullChecks(inner)
}

private val KaFunctionSymbol.isRegexConstructor: Boolean
    get() = this is KaConstructorSymbol &&
        containingClassId?.run { asSingleFqName().asString() } == REGEX_FQ_NAME

// Kotlin's `Regex` is a `java.util.regex.Pattern` on the JVM, which knows how many groups a pattern has. A pattern
// that does not compile has no groups to rely on.
private fun groupCount(pattern: String): Int? =
    runCatching { Pattern.compile(pattern).matcher("").groupCount() }.getOrNull()

private const val REGEX_FQ_NAME = "kotlin.text.Regex"

private const val TO_REGEX_FQ_NAME = "kotlin.text.toRegex"

private val GROUP_VALUES_FQ_NAMES = setOf("kotlin.text.MatchResult.groupValues")

private val MATCH_FQ_NAMES = setOf(
    "kotlin.text.Regex.find",
    "kotlin.text.Regex.matchEntire",
    "kotlin.text.Regex.matchAt",
)
