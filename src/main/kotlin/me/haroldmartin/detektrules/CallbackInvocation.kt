package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.util.OperatorNameConventions

internal enum class CallbackTiming { DORMANT, SYNCHRONOUS, UNKNOWN }

internal fun ResolvedCall<*>.callbackTiming(context: BindingContext): CallbackTiming {
    val name = callbackName
    val count = if (name == REPEAT) repeatCount(context) else null
    val isEmptyRepeat = count != null && count <= 0
    return when {
        name in PACKAGING_CALLS || name in DEFERRED_CALLS || isSequenceStage || isEmptyRepeat -> {
            CallbackTiming.DORMANT
        }
        hasDeclaredCallbackParameters || name in SYNCHRONOUS_CALLS -> {
            CallbackTiming.SYNCHRONOUS
        }
        else -> {
            CallbackTiming.UNKNOWN
        }
    }
}

internal fun ResolvedCall<*>.calledFunction(): KtNamedFunction? =
    DescriptorToSourceUtils.descriptorToDeclaration(resultingDescriptor.original) as? KtNamedFunction

private fun ResolvedCall<*>.invokedFunctionValue(): KtExpression? = (dispatchReceiver as? ExpressionReceiver)
    ?.takeIf { resultingDescriptor.name == OperatorNameConventions.INVOKE && it.type.isBuiltinFunctionalType }
    ?.expression

private val ResolvedCall<*>.consumedSequence: KtExpression?
    get() = sequenceReceiver.takeIf { callbackName in SEQUENCE_TERMINALS }

internal fun ResolvedCall<*>.canRepeatCallback(context: BindingContext): Boolean = when (val name = callbackName) {
    REPEAT -> repeatCount(context)?.let { it > 1 } != false
    "kotlin.Array.<init>" -> true
    else -> hasDeclaredCallbackParameters && name !in SINGLE_INVOCATION_CALLS
}

private fun ResolvedCall<*>.repeatCount(context: BindingContext): Int? {
    val first = valueArgumentsByIndex?.firstOrNull()
    val argument = first?.run { arguments.singleOrNull() }
    return argument?.getArgumentExpression()?.integerValue(context)
}

internal fun ResolvedCall<*>.callbackArguments(context: BindingContext): List<KtExpression> {
    val hasDeclaredParameters = hasDeclaredCallbackParameters
    return valueArguments.flatMap { (parameter, argument) ->
        val type = parameter.original.type
        val isCallable = type.isBuiltinFunctionalType || type.fqNameString?.startsWith("java.util.function.") == true
        argument.arguments.mapNotNull { it.getArgumentExpression() }
            .filter { (!hasDeclaredParameters || isCallable) && it.getType(context).canCarryCallback() }
    }
}

private val ResolvedCall<*>.hasDeclaredCallbackParameters: Boolean
    get() = callbackName.startsWith("kotlin.collections.") || callbackName.startsWith("kotlin.sequences.")

private val ResolvedCall<*>.callbackName: String
    get() = resultingDescriptor.original.fqNameSafe.asString()

private val ResolvedCall<*>.isSequenceStage: Boolean
    get() = callbackName.startsWith("kotlin.sequences.") && resultingDescriptor.returnType?.fqNameString == SEQUENCE

private val ResolvedCall<*>.sequenceReceiver: KtExpression?
    get() = (extensionReceiver as? ExpressionReceiver)?.takeIf { it.type.fqNameString == SEQUENCE }?.expression

// Source walks use the caller's reaching definitions. The control-flow index uses ordinary pseudocode here, so its
// construction cannot invoke the deferred analysis that will use the index.
internal class CallbackSources(
    private val bindingContext: BindingContext,
    private val definitions: (KtNameReferenceExpression) -> Collection<KtExpression>,
) {
    private enum class Search { VALUE, CONTAINED, SEQUENCE }

    fun functions(expression: KtExpression?): Set<KtFunction> = expression?.let { find(it, Search.VALUE) }.orEmpty()

    fun containedFunctions(expression: KtExpression?): Set<KtFunction> =
        expression?.let { find(it, Search.CONTAINED) }.orEmpty()

    fun directInvocations(call: ResolvedCall<*>): List<KtFunction> {
        val callee = (call.call.callElement as? KtCallExpression)?.calleeExpression
            ?.takeIf { call is VariableAsFunctionResolvedCall }
        return listOfNotNull(call.calledFunction()) + functions(callee ?: call.invokedFunctionValue())
    }

    fun argumentInvocations(call: ResolvedCall<*>): List<KtFunction> {
        val arguments = if (call.callbackTiming(bindingContext) == CallbackTiming.DORMANT) {
            emptyList()
        } else {
            call.callbackArguments(bindingContext).flatMap(::functions)
        }
        return arguments + call.consumedSequence?.let { find(it, Search.SEQUENCE) }.orEmpty()
    }

    private fun find(expression: KtExpression, search: Search): Set<KtFunction> = buildSet {
        val functions = this
        buildSet<KtExpression> {
            val walk = DeepRecursiveFunction<KtExpression, Unit> { source ->
                val value = KtPsiUtil.deparenthesize(source) ?: source
                if (add(value)) {
                    val function = value.function()
                    if (function != null) {
                        functions.add(function)
                    } else {
                        value.inputs(search).forEach { callRecursive(it) }
                    }
                }
            }
            walk(expression)
        }
    }

    private fun KtExpression.function(): KtFunction? = when (this) {
        is KtLambdaExpression -> functionLiteral
        is KtNamedFunction -> this
        is KtCallableReferenceExpression -> callableReference.getResolvedCall(bindingContext)?.calledFunction()
        else -> null
    }

    private fun KtExpression.inputs(search: Search): Collection<KtExpression> = when (this) {
        is KtCallExpression -> {
            val call = getResolvedCall(bindingContext)
            call?.inputs(search).orEmpty() + valueArguments.filter { returnsResultOf(it, bindingContext) }
                .flatMap { it.lambdaLiteral()?.resultExpressions(bindingContext).orEmpty() }
        }
        is KtBinaryExpression -> {
            binaryInputs(search)
        }
        is KtNameReferenceExpression -> {
            definitions(this)
        }
        is KtQualifiedExpression -> {
            listOfNotNull(selectorExpression)
        }
        is KtBinaryExpressionWithTypeRHS -> {
            listOf(left)
        }
        is KtBlockExpression -> {
            listOfNotNull(statements.lastOrNull())
        }
        is KtIfExpression -> {
            listOfNotNull(then, `else`)
        }
        is KtWhenExpression -> {
            entries.mapNotNull { it.expression }
        }
        is KtTryExpression -> {
            listOf(tryBlock) + catchClauses.mapNotNull { it.catchBody }
        }
        else -> {
            emptyList()
        }
    }

    private fun KtBinaryExpression.binaryInputs(search: Search): List<KtExpression> = when {
        operationToken == KtTokens.ELVIS -> listOfNotNull(left, right)
        search == Search.CONTAINED -> pairOperands(bindingContext).orEmpty().filterNotNull()
        else -> emptyList()
    }

    private fun ResolvedCall<out CallableDescriptor>.inputs(search: Search): List<KtExpression> = when {
        search == Search.CONTAINED && callbackName in PACKAGING_CALLS -> {
            arguments() + listOfNotNull((extensionReceiver as? ExpressionReceiver)?.expression)
        }
        search != Search.VALUE && isSequenceStage || search == Search.CONTAINED && callbackName in DEFERRED_CALLS -> {
            sequenceInputs(this)
        }
        else -> {
            emptyList()
        }
    }

    private fun sequenceInputs(call: ResolvedCall<*>): List<KtExpression> {
        val arguments = call.valueArguments.filterKeys { it.original.type.fqNameString == SEQUENCE }
        val upstream = arguments.values.flatMap { it.arguments }.mapNotNull { it.getArgumentExpression() }
        return listOfNotNull(call.sequenceReceiver) + call.callbackArguments(bindingContext) + upstream
    }
}

private fun ResolvedCall<*>.arguments(): List<KtExpression> =
    valueArguments.values.flatMap { it.arguments }.mapNotNull { it.getArgumentExpression() }

internal fun MutableValueFlow.callbackSources(): CallbackSources = CallbackSources(bindingContext) { read ->
    val variable = read.referencedVariable(bindingContext)
    variable?.let { callbackReferences(read.containingKtFile).definitions(read, it) }.orEmpty()
        .mapNotNull { it.boundValue() }
}

private const val SEQUENCE = "kotlin.sequences.Sequence"
private const val REPEAT = "kotlin.repeat"
private val PACKAGING_CALLS = ELEMENT_CONTAINER_FACTORIES + TUPLE_CONSTRUCTORS + MAP_FACTORIES +
    setOf("kotlin.lazyOf", "kotlin.to")
private val DEFERRED_CALLS = setOf("kotlin.lazy", "kotlin.sequences.asIterable", "kotlin.sequences.iterator")
private val SYNCHRONOUS_CALLS = setOf(
    "kotlin.Array.<init>", "kotlin.also", "kotlin.apply", "kotlin.let", REPEAT, "kotlin.run",
    "kotlin.runCatching", "kotlin.synchronized", "kotlin.with",
)
private val SINGLE_INVOCATION_CALLS = setOf(
    "kotlin.collections.elementAtOrElse",
    "kotlin.collections.getOrElse",
    "kotlin.collections.getOrPut",
    "kotlin.collections.ifEmpty",
    "kotlin.collections.MutableMap.compute",
    "kotlin.collections.MutableMap.computeIfAbsent",
    "kotlin.collections.MutableMap.computeIfPresent",
    "kotlin.collections.MutableMap.merge",
)
private val SEQUENCE_TERMINALS = setOf(
    "all", "any", "associate", "associateBy", "associateWith", "average", "contains", "count", "elementAt",
    "elementAtOrElse", "elementAtOrNull", "find", "findLast", "first", "firstNotNullOf", "firstNotNullOfOrNull",
    "firstOrNull", "fold", "foldIndexed", "forEach", "forEachIndexed", "groupBy", "indexOf", "indexOfFirst",
    "indexOfLast", "joinTo", "joinToString", "last", "lastIndexOf", "lastOrNull", "max", "maxByOrNull", "maxOrNull",
    "min", "minByOrNull", "minOrNull", "none", "partition", "reduce", "reduceIndexed", "reduceOrNull", "single",
    "singleOrNull", "sum", "sumOf", "toCollection", "toHashSet", "toList", "toMap", "toMutableList", "toMutableSet",
    "toSet", "unzip",
).map { "kotlin.sequences.$it" }.toSet()
