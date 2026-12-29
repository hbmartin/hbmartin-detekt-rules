package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

/**
 * Reports calls to `Map.getValue(key)`, which throws `NoSuchElementException` when the key is
 * missing. Prefer `map[key]` and handle the `null` case, or `getOrElse(key) { ... }`. Calls are found
 * whether the receiver is explicit, a safe call, or implicit, as are callable references such as
 * `map::getValue`. Reading a delegated property from a map with `by map` is not reported.
 *
 * Neither a call nor a reference such as `counts::getValue` is reported when the map was built with
 * `withDefault`, since `getValue` is the only way to read the default. A call is also not reported
 * when a check that control has to pass first shows that the key is present. The check is
 * `key in map`, `key in map.keys`, or `map.containsKey(key)` and can be an earlier operand of `&&`
 * or `||`, an enclosing `if` or `when` branch, or an earlier statement that leaves the block
 * otherwise, such as `if (key !in map) return`. It has to name the same map and the same key. The
 * map has to be a parameter, a local `val`, or a final `val` property, read by its bare name, and
 * not a `MutableMap`, which can lose the key after the check. A map from Java counts as read-only
 * unless it is declared as a mutable type. The key has to be a constant, an enum entry, an object,
 * or such a name as well.
 *
 * <noncompliant>
 * val port = ports.getValue("http")
 * val all = names.map(ports::getValue)
 * </noncompliant>
 *
 * <compliant>
 * val port = ports["http"] ?: DEFAULT_PORT
 * val checked = if ("http" in ports) ports.getValue("http") else DEFAULT_PORT
 * val all = names.mapNotNull(ports::get)
 * </compliant>
 */
class AvoidMapGetValue(config: Config) :
    Rule(
        config,
        "Map.getValue(key) throws NoSuchElementException when the key is missing. " +
            "Prefer map[key] and handle null, or getOrElse(key) { ... }.",
    ),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val isUnchecked = analyzeWithSession(expression) {
            resolvedFunction(expression)?.isMapGetValue == true &&
                !readsDefault(expression.receiver) &&
                !isKeyChecked(expression)
        }
        if (isUnchecked) {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Use [key] or .getOrElse(key) { ... } instead of .getValue(key) " +
                        "in `${expression.getQualifiedExpressionForSelectorOrThis().text}`",
                ),
            )
        }
    }

    override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
        super.visitCallableReferenceExpression(expression)
        val isUnchecked = analyzeWithSession(expression) {
            resolvedCallable(expression)?.isMapGetValue == true && !readsDefault(expression.receiverExpression)
        }
        if (isUnchecked) {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Use ::get instead of ::getValue in `${expression.text}`",
                ),
            )
        }
    }
}

// The property delegate operators share the name but take the owner and the property.
private val KaCallableSymbol.isMapGetValue: Boolean
    get() = fqNameString == GET_VALUE_FQ_NAME && (this as? KaFunctionSymbol)?.run { valueParameters.size } == 1

private val KtCallExpression.receiver: KtExpression?
    get() = getQualifiedExpressionForSelector()?.receiverExpression

// A map from `withDefault` returns its default from `getValue`, there or through a stable `val`. `receiver` is what
// `getValue` is called on, or what a reference to it is bound to.
private fun KaSession.readsDefault(receiver: KtExpression?): Boolean {
    val source = receiver?.let { definitionOf(it) }
    val made = (source as? KtQualifiedExpression)?.selectorExpression ?: source
    return (made as? KtCallExpression)?.let { resolvedFunction(it) }?.fqNameString == WITH_DEFAULT_FQ_NAME
}

private fun KaSession.isKeyChecked(call: KtCallExpression): Boolean {
    val receiver = call.receiver
    val map = stableReference(receiver)?.takeIf { ref ->
        !declaredIsOrExtendsAnyOf(effectiveTypeOf(receiver, ref.variable.returnType), MUTABLE_MAP_FQ_NAMES)
    } ?: return false
    val key = call.valueArguments.singleOrNull()?.getArgumentExpression()?.let { valueIdentity(it) }
    val conditions = if (key != null) dominatingConditions(call).toList() else emptyList()
    val isGuarded = key != null && conditions.any { checkedKey(it, map) == key }
    val isMutableByCheck = isGuarded && isCheckedAsAnyOf(
        element = call,
        target = map,
        fqNames = MUTABLE_MAP_FQ_NAMES,
        conditions = conditions,
    )
    return isGuarded && !isMutableByCheck
}

// The key that a condition shows to be in the map: `key in map`, `key in map.keys`, `map.containsKey(key)`, or
// `map.keys.contains(key)` when it is met, and `key !in map` / `key !in map.keys` when it is not.
private fun KaSession.checkedKey(known: KnownCondition, map: StableReference): ValueIdentity? {
    val expression = known.expression
    val membership = if (known.isMet) KtTokens.IN_KEYWORD else KtTokens.NOT_IN
    val key = when {
        expression is KtBinaryExpression && expression.operationToken == membership -> {
            expression.left?.takeIf { isKeyLookupOnMap(expression.right, resolvedCallableOf(expression), map) }
        }

        expression is KtDotQualifiedExpression && known.isMet -> {
            containsKeyArgument(expression, map)
        }

        else -> {
            null
        }
    }
    return key?.let { valueIdentity(it) }
}

private fun KaSession.containsKeyArgument(check: KtDotQualifiedExpression, map: StableReference): KtExpression? {
    val call = check.selectorExpression as? KtCallExpression
    val function = call?.let { resolvedFunction(it) }
    val isAboutMap = isKeyLookupOnMap(check.receiverExpression, function, map)
    return call?.valueArguments?.singleOrNull()?.getArgumentExpression()?.takeIf { isAboutMap }
}

private fun KaSession.isKeyLookupOnMap(
    receiver: KtExpression?,
    function: KaCallableSymbol?,
    map: StableReference,
): Boolean {
    val isMap = stableReference(receiver) == map
    val isKeys = !isMap && isKeysOf(receiver, map)
    return when {
        function == null -> false
        isMap -> matchesOrOverrides(function, CONTAINS_KEY_FQ_NAMES)
        isKeys -> matchesOrOverrides(function, KEYS_CONTAINS_FQ_NAMES)
        else -> false
    }
}

private fun KaSession.isKeysOf(expression: KtExpression?, map: StableReference): Boolean {
    val read = expression?.let(KtPsiUtil::safeDeparenthesize) as? KtDotQualifiedExpression
    val property = resolvedVariable(read?.selectorExpression)
    val isKeys = read != null && property != null && matchesOrOverrides(property, MAP_KEYS_FQ_NAMES)
    return isKeys && stableReference(read.receiverExpression) == map
}

private const val GET_VALUE_FQ_NAME = "kotlin.collections.getValue"

private const val WITH_DEFAULT_FQ_NAME = "kotlin.collections.withDefault"

private val MUTABLE_MAP_FQ_NAMES = setOf("kotlin.collections.MutableMap")

private val MAP_KEYS_FQ_NAMES = setOf("kotlin.collections.Map.keys")

private val CONTAINS_KEY_FQ_NAMES = setOf(
    "kotlin.collections.Map.containsKey",
    "kotlin.collections.containsKey",
    "kotlin.collections.contains",
)

private val KEYS_CONTAINS_FQ_NAMES = setOf(
    "kotlin.collections.Collection.contains",
    "kotlin.collections.contains",
)
