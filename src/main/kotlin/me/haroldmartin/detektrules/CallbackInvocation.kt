package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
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
@Suppress("TooManyFunctions")
internal class CallbackSources(
    private val bindingContext: BindingContext,
    private val schedules: CallbackSchedules<KtFunction>,
    private val definitions: (KtNameReferenceExpression) -> Collection<KtExpression>?,
) {
    private enum class Search { VALUE, CONTAINED }

    @Suppress("AvoidMutableCollections")
    private val stored = mutableMapOf<KtProperty, List<KtExpression>>()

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

    fun collectedValues(call: ResolvedCall<*>): MaterializedSequenceValues? =
        call.expressionReceiver?.takeIf { call.callbackName in MATERIALIZING_TERMINALS }?.let { input ->
            sequences.collectedValues(input, call.takeLimit(bindingContext))
        }

    fun schedule(call: ResolvedCall<*>, element: KtElement): CallbackSchedule<KtFunction> {
        val range = call.loopConsumption(element, bindingContext)
        val consumed = call.consumedStreams(bindingContext)
        val perElement = consumed.singleOrNull()?.takeIf { call.callbackName in PER_ELEMENT_TERMINALS }
        val callbacks = call.argumentTargets()
        val body = callbacks.schedule(schedules)
        val optional = schedules.choice(listOf(CallbackSchedule.Skip, body))
        val arguments = if (call.canRepeatCallback(bindingContext)) schedules.repeat(optional) else optional
        val stages = when {
            range != null -> {
                sequences.consume(range, CallbackSchedule.Skip, isSingle = true)
            }
            perElement != null -> {
                sequences.consume(perElement, body, isSingle = false)
            }
            else -> {
                val limit = call.takeLimit(bindingContext)
                val upstream = consumed.map {
                    sequences.consume(expression = it, action = CallbackSchedule.Skip, isSingle = false, take = limit)
                }
                schedules.chain(upstream.reduceOrNull(schedules::chain) ?: CallbackSchedule.Skip, arguments)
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

    // An element read from a collection is whatever the collection contains.
    private fun find(
        expression: KtExpression,
        search: Search,
        expanding: Set<KtExpression> = emptySet(),
    ): CallbackTargets {
        val targets = buildSet<KtFunction?> {
            val found = this
            buildSet<KtExpression> {
                val walk = DeepRecursiveFunction<KtExpression, Unit> { source ->
                    val value = KtPsiUtil.deparenthesize(source) ?: source
                    if (add(value)) {
                        val (functions, inputs) = step(value, search, expanding)
                        found.addAll(functions)
                        inputs.forEach { callRecursive(it) }
                    }
                }
                walk(expression)
            }
        }
        return CallbackTargets(targets.filterNotNull().toSet(), null in targets)
    }

    // A value is a function, the elements of an iterated collection, the inputs it comes from, or unknown (null).
    private fun step(
        value: KtExpression,
        search: Search,
        expanding: Set<KtExpression>,
    ): Pair<Set<KtFunction?>, Collection<KtExpression>> {
        val collection = (value as? KtNameReferenceExpression)?.iteratedCollection(bindingContext)
        val function = value.callbackFunction(bindingContext)
        val inputs = if (collection == null && function == null) value.sourceInputs(search) else emptyList()
        return when {
            collection != null -> elements(collection, expanding) to emptyList()
            function != null || inputs == null -> setOf(function) to emptyList()
            else -> emptySet<KtFunction?>() to inputs
        }
    }

    // A collection that is already being expanded can hold anything, so it contributes an unknown element.
    private fun elements(collection: KtExpression, expanding: Set<KtExpression>): Set<KtFunction?> =
        if (collection in expanding) {
            setOf(null)
        } else {
            val contained = find(collection, Search.CONTAINED, expanding + collection)
            if (contained.hasUnknown) contained.functions + null else contained.functions
        }

    private fun KtExpression.sourceInputs(search: Search): Collection<KtExpression>? =
        if (this is KtNameReferenceExpression) {
            val added = if (search == Search.CONTAINED) storedElements() else emptyList()
            definitions(this)?.plus(added)
        } else {
            val isContained = search == Search.CONTAINED
            val call = (this as? KtCallExpression)?.takeIf { isContained }?.getResolvedCall(bindingContext)
            val output = call?.let { resolved ->
                val emitted = collectedValues(resolved)
                if (emitted == null) {
                    resolved.calledFunction()?.takeIf { it.isLocal }?.resultExpressions(bindingContext)
                } else if (emitted.hasUnresolvedInput) {
                    emitted.expressions + listOfNotNull(resolved.expressionReceiver)
                } else {
                    emitted.expressions
                }
            }
            output ?: callbackInputs(isContained, bindingContext).takeIf { it.isNotEmpty() }
        }

    // A local collection also holds what retaining calls such as `add` or `+=` put in it.
    private fun KtNameReferenceExpression.storedElements(): List<KtExpression> {
        val variable = referencedVariable(bindingContext) ?: return emptyList()
        val local = (DescriptorToSourceUtils.descriptorToDeclaration(variable) as? KtProperty)?.takeIf { it.isLocal }
        return local?.let { stored.getOrPut(it) { it.retainedArguments(variable, bindingContext) } }.orEmpty()
    }
}

internal fun ResolvedCall<*>.consumesStream(element: KtElement, context: BindingContext): Boolean =
    loopConsumption(element, context) != null || consumedStreams(context).isNotEmpty()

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

private val MATERIALIZING_TERMINALS = setOf(
    "kotlin.collections.take",
    "kotlin.sequences.toList",
    "kotlin.sequences.toMutableList",
    "kotlin.sequences.toSet",
    "kotlin.sequences.toMutableSet",
    "kotlin.sequences.toHashSet",
    "kotlin.sequences.toCollection",
)

private val COMPARATORS = setOf("kotlin.Comparator", "java.util.Comparator")

private val ITERATOR_NEXT = setOf("kotlin.collections.Iterator.next")
