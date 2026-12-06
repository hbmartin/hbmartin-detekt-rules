package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.sam.SamConstructorDescriptor
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.util.OperatorNameConventions

internal enum class CallbackTiming { DORMANT, SYNCHRONOUS, UNKNOWN }

internal fun ResolvedCall<*>.callbackTiming(context: BindingContext): CallbackTiming {
    val name = callbackName
    val count = if (name == REPEAT) repeatCount(context) else null
    val isEmptyRepeat = count != null && count <= 0
    val isPackaging = name in PACKAGING_CALLS || resultingDescriptor.original is SamConstructorDescriptor
    return when {
        isPackaging || name in DEFERRED_CALLS || isSequenceStage || isEmptyRepeat -> {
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

internal val ResolvedCall<*>.callbackName: String
    get() = resultingDescriptor.original.fqNameSafe.asString()

internal val ResolvedCall<*>.isSequenceStage: Boolean
    get() = callbackName.startsWith("kotlin.sequences.") && resultingDescriptor.returnType?.fqNameString == SEQUENCE

internal val ResolvedCall<*>.expressionReceiver: KtExpression?
    get() = ((extensionReceiver ?: dispatchReceiver) as? ExpressionReceiver)?.expression

// A missing definition model means some target is unknown. An empty reaching set can still grow as calls resolve.
internal class CallbackSources(
    private val bindingContext: BindingContext,
    private val definitions: (KtNameReferenceExpression) -> Collection<KtExpression>?,
) {
    private enum class Search { VALUE, CONTAINED }

    fun functions(expression: KtExpression?): Set<KtFunction> =
        expression?.let { find(it, Search.VALUE).functions }.orEmpty()

    fun containedFunctions(expression: KtExpression?): Set<KtFunction> =
        expression?.let { find(it, Search.CONTAINED).functions }.orEmpty()

    fun schedule(call: ResolvedCall<*>, element: KtElement): CallbackSchedule<KtFunction> {
        val range = call.loopConsumption(element, bindingContext)
        val consumed = range ?: call.streamReceiver()
        val callbacks = if (call.callbackTiming(bindingContext) == CallbackTiming.DORMANT) {
            emptyList()
        } else {
            call.callbackArguments(bindingContext).flatMap { functions(it) }.distinct()
        }
        val argumentSteps = chooseCallbacks(
            listOf(CallbackSchedule.Skip) + callbacks.map { CallbackSchedule.Invoke(it) },
        )
        val arguments = if (callbacks.isNotEmpty() && call.canRepeatCallback(bindingContext)) {
            CallbackSchedule.Repeat(argumentSteps)
        } else {
            argumentSteps
        }
        val stages = consumed?.let { pipeline(it).schedule } ?: CallbackSchedule.Skip
        val consumption = when {
            range != null -> {
                stages
            }
            stages == CallbackSchedule.Skip -> {
                arguments
            }
            call.callbackName in PER_ELEMENT_TERMINALS -> {
                val perElement = callbacks.map { CallbackSchedule.Invoke(it) }
                val action = perElement.takeIf { it.isNotEmpty() }?.let(::chooseCallbacks) ?: CallbackSchedule.Skip
                CallbackSchedule.Repeat(chainCallbacks(listOf(stages, action)))
            }
            else -> {
                chainCallbacks(listOf(CallbackSchedule.Repeat(stages), arguments))
            }
        }
        return chainCallbacks(listOf(directSchedule(call), consumption))
    }

    fun iteration(range: KtExpression): CallbackSchedule<KtFunction> =
        if (bindingContext[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, range] != null) {
            pipeline(range).schedule
        } else {
            CallbackSchedule.Skip
        }

    private fun directSchedule(call: ResolvedCall<*>): CallbackSchedule<KtFunction> {
        val callee = (call.call.callElement as? KtCallExpression)?.calleeExpression
            ?.takeIf { call is VariableAsFunctionResolvedCall }
            ?: call.invokedFunctionValue()
        val named = call.calledFunction()?.let { CallbackSchedule.Invoke(it) } ?: CallbackSchedule.Skip
        return if (callee == null) {
            named
        } else {
            val targets = find(callee, Search.VALUE)
            val alternatives = targets.functions.map { CallbackSchedule.Invoke(it) }
            chooseCallbacks(alternatives + listOfNotNull(CallbackSchedule.Skip.takeIf { targets.hasUnknown }))
        }
    }

    private data class Targets(val functions: Set<KtFunction>, val hasUnknown: Boolean)

    private fun find(expression: KtExpression, search: Search): Targets {
        val targets = buildSet<KtFunction?> {
            val found = this
            buildSet<KtExpression> {
                val walk = DeepRecursiveFunction<KtExpression, Unit> { source ->
                    val value = KtPsiUtil.deparenthesize(source) ?: source
                    if (add(value)) {
                        val function = value.callbackFunction(bindingContext)
                        val inputs = value.sourceInputs(search)
                        if (function != null || inputs == null) {
                            found.add(function)
                        } else {
                            inputs.forEach { callRecursive(it) }
                        }
                    }
                }
                walk(expression)
            }
        }
        return Targets(targets.filterNotNull().toSet(), null in targets)
    }

    private fun KtExpression.sourceInputs(search: Search): Collection<KtExpression>? =
        if (this is KtNameReferenceExpression) {
            definitions(this)
        } else {
            callbackInputs(search == Search.CONTAINED, bindingContext).takeIf { it.isNotEmpty() }
        }

    private fun pipeline(expression: KtExpression): SequencePipeline =
        SequenceCallbacks(bindingContext, ::functions) { it.sourceInputs(Search.VALUE).orEmpty() }
            .pipeline(expression)
}

private fun ResolvedCall<*>.loopConsumption(element: KtElement, context: BindingContext): KtExpression? {
    val loop = element.takeIf { resultingDescriptor.matchesOrOverrides(ITERATOR_NEXT) }
        ?.run { parents.filterIsInstance<KtForExpression>().firstOrNull() }
    return loop?.loopRange?.takeIf { context[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, it] == this }
}

internal fun ResolvedCall<*>.arguments(): List<KtExpression> =
    valueArguments.values.flatMap { it.arguments }.mapNotNull { it.getArgumentExpression() }

internal fun MutableValueFlow.callbackSources(): CallbackSources = CallbackSources(bindingContext) { read ->
    val variable = read.referencedVariable(bindingContext)
    variable?.let { callbackReferences(read.containingKtFile).definitions(read, it) }.orEmpty()
        .mapNotNull { it.boundValue() }
        .takeIf { it.isNotEmpty() }
}

internal const val SEQUENCE = "kotlin.sequences.Sequence"
private const val REPEAT = "kotlin.repeat"
internal val PACKAGING_CALLS = ELEMENT_CONTAINER_FACTORIES + TUPLE_CONSTRUCTORS + MAP_FACTORIES +
    setOf("kotlin.lazyOf", "kotlin.to")
internal val DEFERRED_CALLS = setOf("kotlin.lazy", "kotlin.sequences.asIterable", "kotlin.sequences.iterator")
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
private val PER_ELEMENT_TERMINALS = setOf(
    "kotlin.collections.forEach",
    "kotlin.collections.forEachIndexed",
    "kotlin.sequences.forEach",
    "kotlin.sequences.forEachIndexed",
)

private val ITERATOR_NEXT = setOf("kotlin.collections.Iterator.next")
