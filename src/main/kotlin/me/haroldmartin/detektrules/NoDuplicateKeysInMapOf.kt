package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil

/**
 * Reports a key that appears more than once in one `mapOf(...)` call. The map keeps only the last
 * value given for a key, so every earlier entry with that key is silently dropped. This is usually
 * a copy-and-paste mistake.
 *
 * The rule checks `mapOf`, `mutableMapOf`, `hashMapOf`, `linkedMapOf`, `sortedMapOf`, and
 * kotlinx.collections.immutable's `persistentMapOf` and `persistentHashMapOf`, with entries written
 * as `key to value`, `key.to(value)`, or `Pair(key, value)`. Two keys are the same when they are
 * constants of the same type and value, the same enum entry or object, or the same parameter,
 * local `val`, or final `val` property read by its bare name. Keys computed some other way, such as
 * by a call, are not compared, and neither are constants of different types, such as `1` and `1L`.
 *
 * <noncompliant>
 * val ports = mapOf("http" to 80, "https" to 443, "http" to 8080)
 * </noncompliant>
 *
 * <compliant>
 * val ports = mapOf("http" to 80, "https" to 443, "http-alt" to 8080)
 * </compliant>
 */
class NoDuplicateKeysInMapOf(config: Config) :
    Rule(
        config,
        "A key that appears more than once in mapOf(...) keeps only its last value. " +
            "Remove the duplicate entry or correct its key.",
    ),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val repeated = analyzeWithSession(expression) {
            val isMapBuilder = resolvedFunction(expression)?.fqNameString in MAP_BUILDER_FQ_NAMES
            if (isMapBuilder) repeatedKeys(expression) else emptyList()
        }
        val builder = expression.calleeExpression?.text.orEmpty()
        repeated.forEach { key ->
            report(
                Finding(
                    entity = Entity.from(key),
                    message = "Key `${key.text}` is already in this `$builder`, " +
                        "which keeps only the last value given for it",
                ),
            )
        }
    }
}

// Every key after the first of those that are certain to be equal, in source order.
private fun KaSession.repeatedKeys(call: KtCallExpression): List<KtExpression> = call.valueArguments
    .mapNotNull { argument -> argument.getArgumentExpression()?.let { entryKey(it) } }
    .mapNotNull { key -> valueIdentity(key)?.let { it to key } }
    .groupBy(keySelector = { it.first }, valueTransform = { it.second })
    .values
    .flatMap { it.drop(1) }
    .sortedBy { it.textOffset }

// The key of an entry written as `key to value`, `key.to(value)`, or as a `Pair`, with or without its package.
private fun KaSession.entryKey(entry: KtExpression): KtExpression? {
    val written = KtPsiUtil.safeDeparenthesize(entry)
    val infixKey = (written as? KtBinaryExpression)
        ?.takeIf { resolvedCallableOf(it)?.fqNameString == TO_FQ_NAME }
        ?.left
    val qualified = written as? KtDotQualifiedExpression
    val call = (qualified?.selectorExpression ?: written) as? KtCallExpression
    return infixKey ?: call?.let { callEntryKey(call = it, receiver = qualified?.receiverExpression) }
}

private fun KaSession.callEntryKey(call: KtCallExpression, receiver: KtExpression?): KtExpression? {
    val resolved = resolvedFunctionCall(call)
    val function = resolved?.symbol
    return when {
        function?.fqNameString == TO_FQ_NAME -> receiver
        function is KaConstructorSymbol -> pairKey(resolved, function)
        else -> null
    }
}

// The argument for `first`, which named arguments can put after the value.
private fun pairKey(call: KaFunctionCall<*>, constructor: KaConstructorSymbol): KtExpression? {
    val constructed = constructor.containingClassId?.run { asSingleFqName().asString() }
    return if (constructed == PAIR_FQ_NAME) call.argumentFor(PAIR_KEY_PARAMETER) else null
}

private const val TO_FQ_NAME = "kotlin.to"

private const val PAIR_FQ_NAME = "kotlin.Pair"

private const val PAIR_KEY_PARAMETER = "first"

private val MAP_BUILDER_FQ_NAMES = setOf(
    "kotlin.collections.mapOf",
    "kotlin.collections.mutableMapOf",
    "kotlin.collections.hashMapOf",
    "kotlin.collections.linkedMapOf",
    "kotlin.collections.sortedMapOf",
    "kotlinx.collections.immutable.persistentMapOf",
    "kotlinx.collections.immutable.persistentHashMapOf",
)
