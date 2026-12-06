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

internal fun ResolvedCall<*>.functionValue(): KtExpression? {
    val callee = (call.callElement as? KtCallExpression)?.calleeExpression
        .takeIf { this is VariableAsFunctionResolvedCall }
    val expression = (dispatchReceiver as? ExpressionReceiver)?.takeIf { it.type.isBuiltinFunctionalType }?.expression
    return (callee ?: expression).takeIf { resultingDescriptor.name == OperatorNameConventions.INVOKE }
}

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
        val isCallable = type.isBuiltinFunctionalType || type.fqNameString in COMPARATORS ||
            type.fqNameString?.startsWith("java.util.function.") == true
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
    private val schedules: CallbackSchedules<KtFunction>,
    private val definitions: (KtNameReferenceExpression) -> Collection<KtExpression>?,
) {
    private enum class Search { VALUE, CONTAINED }

    private val sequences = SequenceCallbacks(
        context = bindingContext,
        schedules = schedules,
        functions = { targets(it) },
        inputs = { it.sourceInputs(Search.VALUE).orEmpty() },
    )

    fun functions(expression: KtExpression?): Set<KtFunction> =
        expression?.let { find(it, Search.VALUE).functions }.orEmpty()

    fun containedFunctions(expression: KtExpression?): Set<KtFunction> =
        expression?.let { find(it, Search.CONTAINED).functions }.orEmpty()

    fun schedule(call: ResolvedCall<*>, element: KtElement): CallbackSchedule<KtFunction> {
        val range = call.loopConsumption(element, bindingContext)
        val consumed = range ?: call.streamReceiver(bindingContext)
        val callbacks = call.argumentTargets()
        val body = callbacks.schedule(schedules)
        val optional = schedules.choice(listOf(CallbackSchedule.Skip, body))
        val arguments = if (call.canRepeatCallback(bindingContext)) schedules.repeat(optional) else optional
        val stages = when {
            range != null -> {
                sequences.consume(range, CallbackSchedule.Skip, isSingle = true)
            }
            consumed != null && call.callbackName in PER_ELEMENT_TERMINALS -> {
                sequences.consume(consumed, body, isSingle = false)
            }
            else -> {
                val upstream = consumed?.let { sequences.consume(it, CallbackSchedule.Skip, isSingle = false) }
                schedules.chain(upstream ?: CallbackSchedule.Skip, arguments)
            }
        }
        return schedules.chain(directSchedule(call), stages)
    }

    fun iteration(range: KtExpression): CallbackSchedule<KtFunction> =
        if (bindingContext[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, range] != null) {
            sequences.consume(range, CallbackSchedule.Skip, isSingle = true)
        } else {
            CallbackSchedule.Skip
        }

    private fun directSchedule(call: ResolvedCall<*>): CallbackSchedule<KtFunction> {
        val named = call.calledFunction()
        val callee = call.functionValue()
        return if (named != null) {
            schedules.invoke(named)
        } else {
            callee?.let { targets(it).schedule(schedules) } ?: CallbackSchedule.Skip
        }
    }

    private fun ResolvedCall<*>.argumentTargets(): CallbackTargets =
        if (callbackTiming(bindingContext) == CallbackTiming.DORMANT) {
            UNKNOWN_TARGET
        } else {
            callbackArguments(bindingContext).map { targets(it) }.combined()
        }

    internal fun targets(expression: KtExpression): CallbackTargets = find(expression, Search.VALUE)

    private fun find(expression: KtExpression, search: Search): CallbackTargets {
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
        return CallbackTargets(targets.filterNotNull().toSet(), null in targets)
    }

    private fun KtExpression.sourceInputs(search: Search): Collection<KtExpression>? =
        if (this is KtNameReferenceExpression) {
            definitions(this)
        } else {
            callbackInputs(search == Search.CONTAINED, bindingContext).takeIf { it.isNotEmpty() }
        }
}

private fun ResolvedCall<*>.loopConsumption(element: KtElement, context: BindingContext): KtExpression? {
    val loop = element.takeIf { resultingDescriptor.matchesOrOverrides(ITERATOR_NEXT) }
        ?.run { parents.filterIsInstance<KtForExpression>().firstOrNull() }
    return loop?.loopRange?.takeIf { context[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, it] == this }
}

internal fun ResolvedCall<*>.arguments(): List<KtExpression> =
    valueArguments.values.flatMap { it.arguments }.mapNotNull { it.getArgumentExpression() }

internal fun MutableValueFlow.callbackSources(): CallbackSources =
    CallbackSources(bindingContext, CallbackSchedules()) { read ->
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
private val PER_ELEMENT_TERMINALS = setOf("forEach", "forEachIndexed", "fold", "foldIndexed")
    .flatMap { listOf("kotlin.collections.$it", "kotlin.sequences.$it") }
    .toSet() + setOf(
    "kotlin.collections.map",
    "kotlin.collections.mapNotNull",
    "kotlin.collections.mapIndexed",
    "kotlin.collections.filter",
)

private val COMPARATORS = setOf("kotlin.Comparator", "java.util.Comparator")

private val ITERATOR_NEXT = setOf("kotlin.collections.Iterator.next")
