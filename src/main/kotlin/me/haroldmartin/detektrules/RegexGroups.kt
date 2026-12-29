package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import java.util.regex.Pattern

// Whether the access reads a group that a regular expression match is known to have: group 0, which is the whole
// match, or a group that the constant pattern of the regular expression declares. `groupValues` holds an entry for
// every group of the pattern, with an empty string for a group that took no part in the match.
internal fun KaSession.isKnownRegexGroup(access: KtArrayAccessExpression, index: Int): Boolean {
    val receiver = access.arrayExpression?.let(KtPsiUtil::safeDeparenthesize)
    val groups = receiver as? KtQualifiedExpression
    val property = (groups?.selectorExpression ?: receiver)?.let { resolvedCallableOf(it) }
    val isGroupValues = property != null && matchesOrOverrides(property, GROUP_VALUES_FQ_NAMES)
    val known = if (isGroupValues && index > 0) knownGroupCount(groups?.receiverExpression) else null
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

// The pattern of a regular expression written as `Regex("...")` or `"...".toRegex()`, there or in a stable `val`,
// when any options it is built with leave the pattern's groups as written.
private fun KaSession.constantPattern(regex: KtExpression): String? {
    val source = definition(regex)
    val qualified = source as? KtQualifiedExpression
    val call = (qualified?.selectorExpression ?: source) as? KtCallExpression
    val resolved = call?.let { resolvedFunctionCall(it) }
    val function = resolved?.symbol
    val isConstructor = function?.isRegexConstructor == true
    val isRegexBuild = isConstructor || function?.fqNameString == TO_REGEX_FQ_NAME
    if (resolved == null || !isRegexBuild) return null
    val arguments = resolved.argumentsByParameter()
    val (pattern, options) = if (isConstructor) {
        val (patterns, optionArgs) = arguments.partition { (parameter, _) -> parameter == PATTERN_PARAMETER }
        patterns.singleOrNull()?.second to optionArgs
    } else {
        qualified?.receiverExpression to arguments
    }
    // An argument that is bound to no parameter could be an option that nothing here has looked at.
    val isFullyRead = arguments.size == call.valueArguments.size
    val hasWrittenGroups = isFullyRead && options.all { (_, option) -> keepsGroups(option) }
    return pattern?.takeIf { hasWrittenGroups }?.let { definitionOf(it).evaluate() }?.value as? String
}

// Whether an options argument, one option or a `setOf`/`emptySet` of them, leaves the groups as written. `LITERAL`
// turns every group into plain text, and with `COMMENTS` a `#` hides the rest of its line, so neither is accepted.
private fun KaSession.keepsGroups(options: KtExpression?): Boolean {
    val written = options?.let(KtPsiUtil::safeDeparenthesize)
    val call = ((written as? KtQualifiedExpression)?.selectorExpression ?: written) as? KtCallExpression
    val listed = call?.takeIf { resolvedFunction(it)?.fqNameString in SET_FACTORY_FQ_NAMES }
        ?.run { valueArguments.map { it.getArgumentExpression() } }
    return (listed ?: listOf(written)).all { option -> option?.let { optionName(it) } in GROUP_KEEPING_OPTIONS }
}

private fun KaSession.optionName(option: KtExpression): String? {
    val symbol = (valueIdentity(option) as? ValueIdentity.Singleton)?.symbol
    return (symbol as? KaEnumEntrySymbol)?.fqNameString
}

// What the expression yields once it is known not to be null, looking through a stable `val` to its initializer.
private fun KaSession.definition(expression: KtExpression?): KtExpression? =
    expression?.let { withoutNullChecks(definitionOf(withoutNullChecks(it))) }

// `match!!` and `match ?: return` yield the match itself wherever the code goes on. So does `match ?: handler?.fail()`
// where it is not null, since a fallback of type `Nothing?` has no other value to give.
private tailrec fun KaSession.withoutNullChecks(expression: KtExpression): KtExpression {
    val plain = KtPsiUtil.safeDeparenthesize(expression)
    val isElvis = plain is KtBinaryExpression && plain.operationToken == KtTokens.ELVIS
    val inner = when {
        plain is KtPostfixExpression && plain.operationToken == KtTokens.EXCLEXCL -> plain.baseExpression
        plain is KtBinaryExpression && isElvis && yieldsNoValue(plain.right) -> plain.left
        else -> null
    }
    return if (inner == null) plain else withoutNullChecks(inner)
}

// `isNothingType` holds for `Nothing?` as well.
private fun KaSession.yieldsNoValue(fallback: KtExpression?): Boolean =
    alwaysExits(fallback) || fallback?.expressionType?.isNothingType == true

private val KaFunctionSymbol.isRegexConstructor: Boolean
    get() = this is KaConstructorSymbol &&
        containingClassId?.run { asSingleFqName().asString() } == REGEX_FQ_NAME

// Kotlin's `Regex` is a `java.util.regex.Pattern` on the JVM, which knows how many groups a pattern has. A pattern
// that does not compile has no groups to rely on.
private fun groupCount(pattern: String): Int? =
    runCatching { Pattern.compile(pattern).matcher("").groupCount() }.getOrNull()

private const val REGEX_FQ_NAME = "kotlin.text.Regex"

private const val TO_REGEX_FQ_NAME = "kotlin.text.toRegex"

// The parameter of every `Regex` constructor that takes the pattern. The others take options.
private const val PATTERN_PARAMETER = "pattern"

private val SET_FACTORY_FQ_NAMES = setOf("kotlin.collections.setOf", "kotlin.collections.emptySet")

private val GROUP_KEEPING_OPTIONS = setOf(
    "kotlin.text.RegexOption.IGNORE_CASE",
    "kotlin.text.RegexOption.MULTILINE",
    "kotlin.text.RegexOption.DOT_MATCHES_ALL",
    "kotlin.text.RegexOption.UNIX_LINES",
    "kotlin.text.RegexOption.CANON_EQ",
)

private val GROUP_VALUES_FQ_NAMES = setOf("kotlin.text.MatchResult.groupValues")

private val MATCH_FQ_NAMES = setOf(
    "kotlin.text.Regex.find",
    "kotlin.text.Regex.matchEntire",
    "kotlin.text.Regex.matchAt",
)
