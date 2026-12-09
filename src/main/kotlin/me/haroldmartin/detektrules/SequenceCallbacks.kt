@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import me.haroldmartin.detektrules.SequenceCallbacks.Element
import me.haroldmartin.detektrules.SequenceCallbacks.Output
import me.haroldmartin.detektrules.SequenceCallbacks.PredicateResult
import me.haroldmartin.detektrules.SequenceCallbacks.Producer
import me.haroldmartin.detektrules.SequenceCallbacks.Step
import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.jetbrains.kotlin.descriptors.TypeParameterDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.builtIns
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.TypeUtils
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS
import org.jetbrains.kotlin.types.typeUtil.makeNotNullable
import org.jetbrains.kotlin.types.typeUtil.replaceArgumentsWithStarProjections

// Push each consumer to the point where its input is emitted. A nested producer has its own iteration.
@Suppress("AvoidMutableCollections", "TooManyFunctions")
internal class SequenceCallbacks(
    private val context: BindingContext,
    private val schedules: CallbackSchedules<KtFunction>,
    private val functions: (KtExpression) -> CallbackTargets,
    private val inputs: (KtExpression) -> Collection<KtExpression>,
    private val collectionContents: CollectionRead = { null },
    private val hasElementOrigins: Boolean = false,
) {
    internal sealed interface Producer {
        data object Unknown : Producer
        class Values(val elements: List<Element>, val isMutable: Boolean = false) : Producer
        class Alternatives(val paths: List<Producer>) : Producer
        class Concatenated(val inputs: List<Producer>) : Producer
        class Snapshot(val upstream: Producer) : Producer
        class Zipped(val left: Producer, val right: Producer) : Producer
        class Cyclic(val paths: List<Producer>) : Producer
        class Stage(val upstream: Producer, val step: Step) : Producer
        class Buffer(val upstream: Producer, val compare: SequenceSchedule) : Producer
        class Prefetch(val upstream: Producer, val inputs: List<Producer>) : Producer
    }

    // A synthetic wrapper can have known contents without a source expression for the wrapper itself.
    internal data class Element(
        val expression: KtExpression?,
        val isSpread: Boolean,
        val isOptional: Boolean = false,
        val opaqueMembers: Set<KtExpression>? = null,
        val origins: SequenceOrigins = SequenceOrigins.EMPTY,
    )

    internal sealed interface Step {
        data class Action(val schedule: SequenceSchedule, val initialAccumulator: FoldSeed? = null) : Step
        data class Find(val schedule: SequenceSchedule, val predicate: Predicate) : Step
        data class Capture(val read: KtNameReferenceExpression) : Step
        data class RunningReduce(val operation: Transform, val initial: FoldSeed? = null) : Step
        data class Preserve(
            val schedule: SequenceSchedule,
            val isFilter: Boolean,
            val predicate: Predicate? = null,
        ) : Step
        data class Distinct(val selector: SequenceSchedule, val isIdentityKey: Boolean) : Step
        data class FilterType(val type: KotlinType?, val kind: TypeTest = TypeTest.REIFIED) : Step
        data class Predicate(val results: Set<PredicateResult>, val isInverted: Boolean) : Step
        data class Minus(val isSingle: Boolean, val values: Set<SequenceKey>?) : Step
        data class Group(val size: Int?, val stride: Int?, val hasPartialWindows: Boolean) : Step
        data class Transform(
            val alternatives: Set<Transformation>,
            val isFlattening: Boolean,
            val isNullDropping: Boolean,
            val hasCallbackOutput: Boolean = true,
        ) : Step
        data class Take(val count: Int, val isStoppingPrefix: Boolean = false) : Step
        data object Flatten : Step
        data object WithIndex : Step
        data class ZipTransform(
            val alternatives: Set<ZipTransformation>,
            val hasUnknown: Boolean,
            val hasCallbackOutput: Boolean = true,
        ) : Step
        data object Collect : Step
    }

    internal enum class TypeTest { REIFIED, JVM_REFERENCE, JVM_PRIMITIVE }

    internal sealed interface Output {
        data class Value(val expression: KtExpression) : Output
        data object Input : Output
        data object Unknown : Output
        data object Dropped : Output
    }

    internal data class Transformation(val invoke: SequenceSchedule, val results: Set<Output>)

    internal data class ZipTransformation(
        val target: CallbackTarget,
        val parameters: List<ValueParameterDescriptor?>,
        val results: Set<KtExpression>,
        val hasUnboundDispatchReceiver: Boolean,
    )

    internal data class PredicateResult(val expression: KtExpression, val input: VariableDescriptor?)

    private data class Read(val expression: KtExpression, val isPublication: Boolean = false)
    private data class IterationSite(val source: KtExpression, val use: Read)

    private data class Materialization(val site: IterationSite, val take: Int?)

    private val producers = mutableMapOf<IterationSite, Producer>()
    private val materialized = mutableMapOf<Materialization, Compilation>()
    private val collecting = mutableSetOf<Materialization>()
    private val destinationOutputs = mutableMapOf<IterationSite, MaterializedSequenceValues>()
    private val resolvingDestinations = mutableSetOf<IterationSite>()
    private val building = mutableSetOf<IterationSite>()

    @Suppress("AvoidVarsExceptWithDelegate")
    private var materializationCutoffs = 0

    @Suppress("AvoidVarsExceptWithDelegate")
    private var producerPlans = 0
    private val activeCopies = mutableSetOf<KtExpression>()

    fun consume(
        expression: KtExpression,
        action: SequenceSchedule,
        mode: StreamIteration = StreamIteration.MAY_STOP,
        take: Int? = null,
        use: KtExpression = expression,
    ): SequenceSchedule = compile(
        expression = expression,
        step = Step.Action(action).takeUnless { action == CallbackSchedule.Skip },
        mode = mode,
        take = take,
        use = Read(use),
    ).schedule

    // Unlike forEach, walk each known element in order instead of summarizing repeated emissions. A summary merges the
    // first call, whose accumulator is the seed, with later calls, whose accumulator may be any earlier result.
    fun consumeFold(
        expression: KtExpression,
        action: SequenceSchedule,
        seed: FoldSeed,
        use: KtExpression,
    ): SequenceSchedule = compile(
        expression = expression,
        step = Step.Action(action, seed).takeUnless { action == CallbackSchedule.Skip },
        mode = StreamIteration.EXHAUSTIVE,
        take = null,
        use = Read(use),
    ).schedule

    fun consumeUntilMatch(expression: KtExpression, targets: CallbackTargets, use: KtExpression): SequenceSchedule {
        val action = targets.schedule(schedules, context, slot = 0)
        return compile(
            expression = expression,
            step = Step.Find(action, predicate(targets, inverted = false)),
            mode = StreamIteration.EXHAUSTIVE,
            take = null,
            use = Read(use),
        ).schedule
    }

    fun collectedValues(
        expression: KtExpression,
        take: Int?,
        use: KtExpression = expression,
    ): MaterializedSequenceValues = collect(expression, take, Read(use)).materialized

    fun analyzeCollection(expression: KtExpression, take: Int?): Compilation =
        collect(expression, take, Read(expression))

    fun publishedValues(expression: KtExpression, use: KtExpression): MaterializedSequenceValues =
        collect(expression, null, Read(use, isPublication = true)).materialized

    fun destinationValues(call: ResolvedCall<*>, use: KtExpression): MaterializedSequenceValues {
        val expression = call.call.callElement as? KtExpression
        val source = call.destinationInput(context)
        if (expression == null || source == null) {
            return MaterializedSequenceValues(emptySet(), hasUnresolvedInput = true)
        }
        val site = IterationSite(expression, Read(use))
        return destinationOutputs[site] ?: if (resolvingDestinations.add(site)) {
            try {
                val before = materializationCutoffs
                val output = destinationOutput(call, source, site.use)
                if (materializationCutoffs == before) destinationOutputs[site] = output
                output
            } finally {
                resolvingDestinations.remove(site)
            }
        } else {
            cutOffMaterialization()
        }
    }

    fun cutOffMaterialization(): MaterializedSequenceValues {
        materializationCutoffs++
        return MaterializedSequenceValues(
            expressions = emptySet(),
            hasUnresolvedInput = false,
            hasUnknownOutput = true,
            origins = SequenceOrigins(hasUnrecordedMembers = true),
        )
    }

    private fun destinationOutput(call: ResolvedCall<*>, source: KtExpression, read: Read): MaterializedSequenceValues {
        val step = destinationStep(call)
        return if (step == null) {
            collect(source, null, read).materialized
        } else {
            val upstream = producer(source, read)
            val compiler = SequenceScheduleCompiler(context, schedules, hasElementOrigins) { producer(it, read) }
            val output = compiler.compile(Producer.Stage(upstream, step), Step.Collect, StreamIteration.EXHAUSTIVE)
                .materialized
            val ordered = upstream.exactElements()?.let { order -> destinationOrder(step, order, context) }
            val empty = emptyList<KtExpression>().takeIf { output.expressions.isEmpty() && !output.hasUnknownElements }
            output.copy(ordered = ordered ?: empty)
        }
    }

    private fun destinationStep(call: ResolvedCall<*>): Step? {
        val name = call.callbackName.substringAfterLast('.')
        val targets = call.argumentAt(1)?.takeIf { name in DESTINATION_MAPPERS || name in DESTINATION_PREDICATES }
            ?.let(functions)
            ?: UNKNOWN_TARGET
        return when {
            name in DESTINATION_MAPPERS -> mapper(targets, "kotlin.sequences." + name.removeSuffix("To"), call)
            name in DESTINATION_PREDICATES -> predicate(targets, name == "filterNotTo")
            name == "filterIsInstanceTo" -> call.typeFilter(classArgument = 1)
            else -> null
        }
    }

    private fun ResolvedCall<*>.typeFilter(classArgument: Int): Step.FilterType {
        val reified = typeArguments.entries.singleOrNull { it.key.isReified }?.value
        return if (reified != null) Step.FilterType(reified) else classFilter(argumentAt(classArgument))
    }

    private fun classFilter(argument: KtExpression?): Step.FilterType {
        val access = KtPsiUtil.deparenthesize(argument) as? KtQualifiedExpression
        val literal = access?.run { receiverExpression.unwrapped() } as? KtClassLiteralExpression
        val receiver = literal?.receiverExpression
        val type = receiver?.let { context[BindingContext.DOUBLE_COLON_LHS, it] as? DoubleColonLHS.Type }?.type
        val conversion = access?.run {
            selectorExpression.getResolvedCall(this@SequenceCallbacks.context)?.callbackName
        }
        val isPrimitive = type != null && KotlinBuiltIns.isPrimitiveType(type) &&
            (conversion == "kotlin.jvm.java" || conversion == "kotlin.jvm.javaPrimitiveType")
        val target = type.takeIf { conversion == "kotlin.jvm.java" || conversion == "kotlin.jvm.javaObjectType" }
            ?.jvmClassType()
        val kind = if (isPrimitive) TypeTest.JVM_PRIMITIVE else TypeTest.JVM_REFERENCE
        return Step.FilterType(target, kind)
    }

    private fun predicate(targets: CallbackTargets, inverted: Boolean, slot: Int = 0): Step.Predicate {
        val results = targets.targets.flatMap { target ->
            val parameter = target.parameter(slot, context)
            (target.body as? KtDeclarationWithBody)?.resultExpressions(context).orEmpty()
                .flatMap(::outputExpressions)
                .map { PredicateResult(it, parameter) }
        }.toSet()
        return Step.Predicate(results.takeUnless { targets.hasUnknown }.orEmpty(), inverted)
    }

    private fun collect(expression: KtExpression, take: Int?, use: Read): Compilation {
        val key = Materialization(IterationSite(expression.unwrapped(), use), take)
        return materialized[key] ?: if (collecting.add(key)) {
            try {
                val before = materializationCutoffs
                val result = compile(
                    expression = expression,
                    step = Step.Collect,
                    mode = StreamIteration.EXHAUSTIVE,
                    take = take,
                    use = use,
                )
                val ordered = producer(expression, use).exactElements(take)
                val collected = result.copy(materialized = result.materialized.copy(ordered = ordered))
                if (materializationCutoffs == before) materialized[key] = collected
                collected
            } finally {
                collecting.remove(key)
            }
        } else {
            Compilation(
                schedule = CallbackSchedule.Pending,
                materialized = cutOffMaterialization(),
                requests = 0,
            )
        }
    }

    internal data class Compilation(
        val schedule: SequenceSchedule,
        val materialized: MaterializedSequenceValues,
        val requests: Int,
        val producerPlans: Int = 0,
        val peakZipProbes: Int = 0,
        val pairs: List<ZipValue> = emptyList(),
        val replayEmissions: Int = 0,
    )

    fun analyze(expression: KtExpression): Compilation =
        compile(expression = expression, step = null, mode = StreamIteration.MAY_STOP, take = null)

    private fun compile(
        expression: KtExpression,
        step: Step?,
        mode: StreamIteration,
        take: Int?,
        use: Read = Read(expression),
    ): Compilation {
        val before = producerPlans
        val upstream = producer(expression, use)
        val capped = if (take != null) Producer.Stage(upstream, Step.Take(take.coerceAtLeast(0))) else upstream
        val compiler = SequenceScheduleCompiler(context, schedules, hasElementOrigins) { producer(it, use) }
        return compiler.compile(capped, step, mode).copy(producerPlans = producerPlans - before)
    }

    private data class Plan(
        val call: ResolvedCall<*>?,
        val sources: List<IterationSite>,
        val hasUnknownReceiver: Boolean,
    )

    private fun producer(expression: KtExpression, use: Read): Producer {
        val source = expression.unwrapped()
        val site = IterationSite(source, use)
        return producers[site] ?: if (building.add(site)) {
            try {
                buildProducer(site)
            } finally {
                building.remove(site)
            }
        } else {
            materializationCutoffs++
            Producer.Unknown
        }
    }

    private fun buildProducer(root: IterationSite): Producer {
        val before = materializationCutoffs
        val plans = mutableMapOf<IterationSite, Plan>()
        val graph = ProducerDependencies(root) { site ->
            if (site in producers || site != root && site in building) {
                emptyList()
            } else {
                producerPlans++
                plan(site).also { plans[site] = it }.sources
            }
        }
        val results = mutableMapOf<IterationSite, Producer>()
        graph.components.forEach { group ->
            val lowered = group.map { resultAt(it, plans[it], results) }
            val isCyclic = group.size > 1 || plans[group.singleOrNull()]?.sources.orEmpty().any { it in group }
            val summary = Producer.Cyclic(lowered.distinct()).takeIf { isCyclic }
            group.zip(lowered).forEach { (input, value) -> results[input] = summary ?: value }
        }
        if (materializationCutoffs == before) producers.putAll(results)
        return results.getValue(root)
    }

    private fun resultAt(site: IterationSite, plan: Plan?, results: Map<IterationSite, Producer>): Producer {
        return producers[site] ?: if (plan != null) {
            val lowered = lower(plan, site.use, plan.sources.map { results[it] ?: Producer.Unknown })
            val read = (site.source as? KtNameReferenceExpression)?.takeIf {
                hasElementOrigins && it.memberInitializerOwner(context) != null
            }
            when {
                lowered == Producer.Unknown -> Producer.Values(listOf(Element(site.source, isSpread = true)))
                read != null -> Producer.Stage(lowered, Step.Capture(read))
                else -> lowered
            }
        } else {
            materializationCutoffs++
            Producer.Unknown
        }
    }

    private fun plan(site: IterationSite): Plan {
        val (source, use) = site
        val call = when (source) {
            is KtCallExpression -> source.getResolvedCall(context)
            is KtBinaryExpression -> source.operationReference.getResolvedCall(context)
            else -> null
        }
        val receiver = call?.streamReceiver(context)
        val dependencies = call?.let { upstreamInputs(it, receiver, source) } ?: inputs(source)
        val read = if (call?.callbackName in COLLECTION_CONCATENATIONS) Read(source) else use
        val hasReceiverInput = call?.run { isSequenceStage || callbackName in COLLECTION_CONCATENATIONS } == true
        return Plan(
            call = call,
            sources = dependencies.map { IterationSite(it.unwrapped(), read) },
            hasUnknownReceiver = receiver == null && hasReceiverInput,
        )
    }

    private fun upstreamInputs(
        call: ResolvedCall<*>,
        receiver: KtExpression?,
        source: KtExpression,
    ): Collection<KtExpression> = when {
        call.callbackName in STREAM_FACTORIES || call.callbackName in MUTABLE_COLLECTION_COPIES ||
            call.callbackName == GENERATE_SEQUENCE -> {
            emptyList()
        }
        call.callbackName in STREAM_ADAPTERS || call.callbackName in COLLECTION_RECEIVER_RESULTS -> {
            listOfNotNull(receiver)
        }
        call.callbackName in COLLECTION_CONCATENATIONS -> {
            listOfNotNull(receiver, call.arguments().singleOrNull().takeIf { call.hasBulkOperand() })
        }
        call.callbackName in COLLECTION_DESTINATIONS -> {
            listOfNotNull(call.destination())
        }
        call.isSequenceStage -> {
            listOfNotNull(receiver) + call.streamOperands()
        }
        else -> {
            inputs(source)
        }
    }

    private fun lower(plan: Plan, use: Read, inputs: List<Producer>): Producer {
        val sources = listOfNotNull(Producer.Unknown.takeIf { plan.hasUnknownReceiver }) + inputs
        val call = plan.call ?: return alternatives(sources)
        return when (call.callbackName) {
            in STREAM_FACTORIES -> {
                factory(call, use)
            }
            in MUTABLE_COLLECTION_COPIES -> {
                copiedCollection(call, use)
            }
            in STREAM_ADAPTERS, in COLLECTION_DESTINATIONS, in COLLECTION_RECEIVER_RESULTS -> {
                sources.singleOrNull() ?: Producer.Unknown
            }
            in COLLECTION_CONCATENATIONS -> {
                Producer.Snapshot(concatenate(call, sources))
            }
            else -> {
                if (call.isSequenceStage) lowerSequence(call, sources) else alternatives(sources)
            }
        }
    }

    private fun lowerSequence(call: ResolvedCall<*>, sources: List<Producer>): Producer = when (call.callbackName) {
        GENERATE_SEQUENCE -> {
            val next = call.argumentAt(call.resultingDescriptor.valueParameters.lastIndex)
            val seed = call.generatorSeedCallback()?.let(::generatorOperation)
            generatedSequence(call = call, context = context, next = generatorOperation(next), seed = seed)
        }
        SEQUENCE_ZIP -> {
            zip(call, sources)
        }
        "kotlin.sequences.withIndex" -> {
            Producer.Stage(sources.firstOrNull() ?: Producer.Unknown, Step.WithIndex)
        }
        SEQUENCE_PLUS, "kotlin.sequences.plusElement" -> {
            concatenate(call, sources)
        }
        in RUNNING_FOLDS -> {
            runningFold(call, sources)
        }
        else -> {
            attach(call, sources)
        }
    }

    // The callable is evaluated during iteration. Only its results supply materialized values.
    private fun generatorOperation(argument: KtExpression?): Step.Transform {
        val targets = argument?.let(functions) ?: UNKNOWN_TARGET
        val mapped = mapper(targets, "kotlin.sequences.mapNotNull")
        val outputs = mapped.alternatives.map { path ->
            path.copy(results = path.results.map { if (it == Output.Unknown) Output.Input else it }.toSet())
        }
        return mapped.copy(alternatives = outputs.toSet())
    }

    private fun zip(call: ResolvedCall<*>, sources: List<Producer>): Producer {
        val left = sources.firstOrNull() ?: Producer.Unknown
        val right = sources.getOrNull(1) ?: Producer.Unknown
        val zipped = Producer.Zipped(left, right)
        return call.argumentAt(1)?.let { Producer.Stage(zipped, zipTransform(functions(it), call)) } ?: zipped
    }

    private fun zipTransform(targets: CallbackTargets, call: ResolvedCall<*>): Step.ZipTransform {
        val alternatives = targets.targets.map { target ->
            val declaration = target.body as? KtDeclarationWithBody
            ZipTransformation(
                target = target,
                parameters = (0..1).map { target.parameter(it, context) },
                results = declaration?.resultExpressions(context).orEmpty().flatMap(::outputExpressions).toSet(),
                hasUnboundDispatchReceiver = target.hasUnboundDispatchReceiver(context),
            )
        }
        return Step.ZipTransform(alternatives.toSet(), targets.hasUnknown, call.mapperResultType().canCarryCallback())
    }

    private fun concatenate(call: ResolvedCall<*>, sources: List<Producer>): Producer {
        val element = call.arguments().singleOrNull()
        val parts = if (call.hasBulkOperand()) {
            sources
        } else {
            sources + Producer.Values(listOf(Element(element, isSpread = false)))
        }
        val joined = Producer.Concatenated(parts)
        return if (call.resultingDescriptor.returnType?.isOrExtendsAnyOf(SET_RESULT_TYPES) == true) {
            Producer.Stage(joined, Step.Distinct(CallbackSchedule.Skip, isIdentityKey = true))
        } else {
            joined
        }
    }

    private fun ResolvedCall<*>.hasBulkOperand(): Boolean =
        valueArguments.keys.singleOrNull()?.run { original.type.fqNameString } in MINUS_OPERANDS

    private fun factory(call: ResolvedCall<*>, use: Read): Producer {
        val arguments = call.valueArguments.values.flatMap { it.arguments }
            .takeUnless { call.callbackName == BUILD_LIST }
            .orEmpty()
        val isNullDropping = call.callbackName == "kotlin.collections.listOfNotNull"
        val elements = arguments.mapNotNull { argument ->
            val value = argument.getArgumentExpression()
            val isSpread = argument.getSpreadElement() != null
            val isDropped = isNullDropping && value?.isNullLiteral() == true
            Element(value, isSpread, isNullDropping && value.mayBeNull(context)).takeUnless { isDropped }
        }
        val factory = (call.call.callElement as? KtCallExpression)?.takeIf { call.callbackName in MUTABLE_FACTORIES }
        val isSet = call.callbackName in SET_FACTORIES
        val seedElements = if (isSet) elements.distinctBy { it.expression?.sequenceKey(context) ?: it } else elements
        val initial = Producer.Values(seedElements)
        val seed = initial.seed()
        val fallback = if (factory != null && !use.isAllocation(factory)) seed.uncertain() else seed
        val contents = factory?.let { readCollection(it, use, seed) }
        val current = contents ?: fallback
        return when {
            isSet -> setProducer(call, current)
            factory != null -> if (use.isAllocation(factory) && contents == null) initial else current.producer()
            else -> initial
        }
    }

    private fun Read.isAllocation(factory: KtCallExpression): Boolean =
        !isPublication && generateSequence<KtExpression>(factory) { it.parent as? KtQualifiedExpression }
            .any { it == expression }

    private fun setProducer(call: ResolvedCall<*>, current: CollectionContents): Producer {
        val positions = current.ordered ?: return current.producer()
        val elements = positions.distinctBy { it.sequenceKey(context) ?: it }
        val isUnordered = elements.size > 1 &&
            (call.callbackName == "kotlin.collections.hashSetOf" || elements.any { it.sequenceKey(context) == null })
        val contents = current.copy(elements = elements.toSet(), ordered = elements.takeUnless { isUnordered })
        val producer = contents.producer()
        return if (isUnordered) Producer.Stage(producer, Step.Take(elements.size)) else producer
    }

    private fun copiedCollection(call: ResolvedCall<*>, use: Read): Producer {
        val factory = call.call.callElement as? KtCallExpression
        val receiver = call.streamReceiver(context)
        if (factory == null || receiver == null || !activeCopies.add(factory)) return Producer.Unknown
        return try {
            val emitted = collectedValues(receiver, null, factory)
            val seed = CollectionContents(
                elements = emitted.expressions,
                ordered = emitted.ordered,
                hasUnknown = emitted.hasUnresolvedInput,
                hasOpaqueOutput = emitted.hasUnknownOutput,
                nestedElements = emitted.nestedExpressions,
                origins = emitted.origins,
            )
            // The incoming flow at the factory precedes construction. The call result already contains the seed.
            val result = use.expression.unwrapped()
            val selector = (result as? KtQualifiedExpression)?.selectorExpression
            val isCreation = !use.isPublication && (result == factory || selector == factory)
            val contents = if (isCreation) {
                seed
            } else {
                val fallback = if (use.isAllocation(factory)) seed else seed.uncertain()
                readCollection(factory, use, seed) ?: fallback
            }
            contents.producer()
        } finally {
            activeCopies.remove(factory)
        }
    }

    private fun readCollection(factory: KtCallExpression, use: Read, seed: CollectionContents): CollectionContents? {
        val query = CollectionQuery(
            factory = factory,
            use = use.expression,
            seed = seed,
            isPublication = use.isPublication,
        )
        return collectionContents(query)
    }

    private fun runningFold(call: ResolvedCall<*>, sources: List<Producer>): Producer {
        val initial = call.argumentAt(0) ?: return Producer.Unknown
        val seed = Producer.Values(listOf(Element(initial, isSpread = false)))
        val name = call.callbackName
        val slot = name.substringAfterLast('.').elementSlot()
        val targets = call.argumentAt(1)?.let(functions) ?: UNKNOWN_TARGET
        val operation = Step.RunningReduce(mapper(targets, name, call), targets.foldSeed(initial, slot - 1, context))
        return Producer.Concatenated(listOf(seed, Producer.Stage(alternatives(sources), operation)))
    }

    private fun attach(call: ResolvedCall<*>, sources: List<Producer>): Producer {
        val upstream = alternatives(sources)
        val targets = call.callbackArguments(context).map(functions).combined()
        val name = call.callbackName
        val count = call.takeLimit(context)
        val slot = name.substringAfterLast('.').elementSlot()
        val action = targets.schedule(schedules, context, slot.takeUnless { name in BUFFERED })
        return when {
            count != null -> {
                Producer.Stage(upstream, Step.Take(count.coerceAtLeast(0)))
            }
            name in BUFFERED -> {
                val paths = (upstream as? Producer.Alternatives)?.paths ?: listOf(upstream)
                alternatives(paths.map { Producer.Buffer(it, action) })
            }
            name in MAPPING_STAGES -> {
                val operation = mapper(targets, name, call)
                val step = if (name in RUNNING_REDUCTIONS) Step.RunningReduce(operation) else operation
                Producer.Stage(upstream, step)
            }
            name in GROUPING -> {
                grouped(call, upstream, targets)
            }
            name == "kotlin.sequences.distinct" || name == "kotlin.sequences.distinctBy" -> {
                distinct(upstream, name, targets)
            }
            name == "kotlin.sequences.filterIsInstance" -> {
                Producer.Stage(upstream, call.typeFilter(classArgument = 0))
            }
            name == SEQUENCE_MINUS || name == "kotlin.sequences.minusElement" -> {
                minus(call, sources)
            }
            name == "kotlin.sequences.flatten" -> {
                Producer.Stage(upstream, Step.Flatten)
            }
            else -> {
                val filter = sequencePredicate(name, targets, slot)
                Producer.Stage(upstream, Step.Preserve(action, name in FILTERS, filter))
            }
        }
    }

    private fun sequencePredicate(name: String, targets: CallbackTargets, slot: Int): Step.Predicate? =
        name.takeIf { it in PREDICATE_FILTERS }
            ?.let { predicate(targets, it == "kotlin.sequences.filterNot", slot) }

    private fun grouped(call: ResolvedCall<*>, upstream: Producer, targets: CallbackTargets): Producer {
        val grouped = Producer.Stage(upstream, call.grouping())
        return if (call.callbackArguments(context).isEmpty()) {
            grouped
        } else {
            Producer.Stage(grouped, mapper(targets, call.callbackName, call))
        }
    }

    private fun distinct(upstream: Producer, name: String, targets: CallbackTargets): Producer {
        val isIdentity = name == "kotlin.sequences.distinct" ||
            targets.functions.isNotEmpty() && !targets.hasUnknown &&
            targets.targets.all { transform(it, name).results == setOf(Output.Input) }
        return Producer.Stage(upstream, Step.Distinct(targets.schedule(schedules, context, slot = 0), isIdentity))
    }

    private fun mapper(targets: CallbackTargets, name: String, call: ResolvedCall<*>? = null): Step.Transform {
        val modeled = targets.targets.map { transform(it, name) }
        val unknown = Transformation(CallbackSchedule.Skip, setOf(Output.Unknown))
        val paths = modeled + listOfNotNull(unknown.takeIf { targets.hasUnknown || modeled.isEmpty() })
        val result = call?.mapperResultType()
        val isFlattening = name in FLAT_MAP
        val element = if (isFlattening) result?.arguments?.singleOrNull()?.type else result
        return Step.Transform(
            alternatives = paths.toSet(),
            isFlattening = isFlattening,
            isNullDropping = name in NULL_DROPPING,
            hasCallbackOutput = element.canCarryCallback(),
        )
    }

    private fun ResolvedCall<*>.mapperResultType(): KotlinType? =
        resultingDescriptor.valueParameters.lastOrNull()?.type?.takeIf { it.isBuiltinFunctionalType }
            ?.getReturnTypeFromFunctionType()

    private fun ResolvedCall<*>.grouping(): Step.Group {
        val isWindow = callbackName == "kotlin.sequences.windowed"
        val isPair = callbackName == "kotlin.sequences.zipWithNext"
        val size = if (isPair) 2 else argumentAt(0)?.integerValue(context)?.takeIf { it > 0 }
        val stride = when {
            isPair -> 1
            isWindow -> if (argumentAt(1) == null) 1 else argumentAt(1)?.integerValue(context)?.takeIf { it > 0 }
            else -> size
        }
        val partialArgument = argumentAt(2)
        val hasPartialWindows = !isPair &&
            (!isWindow || partialArgument != null && partialArgument.sequenceKey(context)?.value != false)
        return Step.Group(size, stride, hasPartialWindows)
    }

    private fun minus(call: ResolvedCall<*>, sources: List<Producer>): Producer {
        val right = sources.drop(1)
        val isSingle = call.streamOperands().isEmpty()
        val excluded = if (isSingle) {
            call.argumentAt(0)?.sequenceKey(context)?.let(::setOf)
        } else {
            right.singleOrNull()?.exactElements()?.run {
                val keys = map { it.sequenceKey(context) }
                keys.filterNotNull().toSet().takeIf { keys.none { key -> key == null } }
            }
        }
        val filtered = Producer.Stage(sources.firstOrNull() ?: Producer.Unknown, Step.Minus(isSingle, excluded))
        return if (right.isEmpty()) filtered else Producer.Prefetch(filtered, right)
    }

    private fun ResolvedCall<*>.streamOperands(): List<KtExpression> {
        val operandTypes = if (callbackName == SEQUENCE_MINUS || callbackName == SEQUENCE_PLUS) {
            MINUS_OPERANDS
        } else {
            setOf(SEQUENCE)
        }
        return valueArguments.filterKeys { it.original.type.fqNameString in operandTypes }.values
            .flatMap { it.arguments }
            .mapNotNull { it.getArgumentExpression() }
    }

    private fun transform(target: CallbackTarget, name: String): Transformation {
        val slot = name.substringAfterLast('.').elementSlot()
        val input = target.input(slot, context)
        val parameter = input?.parameter
        val results = (target.body as? KtDeclarationWithBody)?.resultExpressions(context).orEmpty()
        val outputs = results.flatMap { expression ->
            outputExpressions(expression).map { value ->
                when {
                    name in NULL_DROPPING && value.isNullLiteral() -> Output.Dropped
                    value is KtNameReferenceExpression && parameter != null &&
                        value.referencedVariable(context)?.original == parameter.original -> Output.Input
                    else -> Output.Value(value)
                }
            }
        }
        return Transformation(
            schedules.invoke(
                body = target.body,
                isConsumedResult = true,
                input = input,
                origin = target.origin,
            ),
            outputs.ifEmpty { listOf(Output.Unknown) }.toSet(),
        )
    }
}

private fun ResolvedCall<*>.generatorSeedCallback(): KtExpression? {
    val parameters = resultingDescriptor.original.valueParameters
    val first = parameters.firstOrNull()
    return argumentAt(0).takeIf { parameters.size > 1 && first?.run { type.isBuiltinFunctionalType } == true }
}

private fun generatedSequence(
    call: ResolvedCall<*>,
    context: BindingContext,
    next: Step.Transform,
    seed: Step.Transform?,
): Producer {
    val tail = Producer.Stage(Producer.Unknown, next)
    val first = call.argumentAt(0)
    return when {
        call.resultingDescriptor.valueParameters.size == 1 || first == null -> {
            tail
        }
        seed != null -> {
            val firstProducer = Producer.Stage(Producer.Values(listOf(Element(null, isSpread = false))), seed)
            val hasNext = seed.alternatives.any { path -> path.results.any { it != Output.Dropped } }
            if (hasNext) Producer.Concatenated(listOf(firstProducer, tail)) else firstProducer
        }
        first.isNullLiteral() -> {
            Producer.Values(emptyList())
        }
        else -> {
            val element = Element(first, isSpread = false, isOptional = first.mayBeNull(context))
            val firstProducer = Producer.Values(listOf(element))
            Producer.Concatenated(listOf(firstProducer, tail))
        }
    }
}

internal fun outputExpressions(expression: KtExpression): List<KtExpression> {
    val walk = DeepRecursiveFunction<KtExpression, List<KtExpression>> { source ->
        val value = KtPsiUtil.deparenthesize(source) ?: source
        val branches = when (value) {
            is KtBlockExpression -> listOfNotNull(value.statements.lastOrNull())
            is KtIfExpression -> listOfNotNull(value.then, value.`else`)
            is KtWhenExpression -> value.entries.mapNotNull { it.expression }
            else -> emptyList()
        }
        if (branches.isEmpty()) listOf(value) else branches.flatMap { callRecursive(it) }
    }
    return walk(expression)
}

private fun alternatives(paths: List<Producer>): Producer {
    val distinct = paths.distinct()
    return distinct.singleOrNull() ?: if (distinct.isEmpty()) Producer.Unknown else Producer.Alternatives(distinct)
}

internal fun Step.Predicate.accepts(
    value: KtExpression?,
    context: BindingContext,
    pair: List<ZipValue> = emptyList(),
): Boolean? = results.map { it.matches(value, context, pair) }.distinct().singleOrNull()?.let { it != isInverted }

private fun PredicateResult.matches(value: KtExpression?, context: BindingContext, pair: List<ZipValue>): Boolean? {
    val isConstant = expression.sequenceKey(context)?.value as? Boolean
    val parameter = input
    if (isConstant != null || parameter == null) return isConstant
    val read = (expression as? KtNameReferenceExpression)?.referencedVariable(context)
    return if (read?.original == parameter.original) {
        value?.sequenceKey(context)?.value as? Boolean
    } else {
        value?.integerValue(context)?.let { expression.compareElement(parameter, it, context) }
            ?: pairMatch(parameter, context, pair)
    }
}

private fun PredicateResult.pairMatch(
    parameter: VariableDescriptor,
    context: BindingContext,
    pair: List<ZipValue>,
): Boolean? {
    val comparison = (expression as? KtBinaryExpression)?.takeIf { pair.isNotEmpty() } ?: return null
    val left = comparison.left.pairInteger(parameter, context, pair)
    val right = comparison.right.pairInteger(parameter, context, pair)
    return when {
        left == null || right == null -> null
        comparison.operationToken == KtTokens.EQEQ -> left == right
        comparison.operationToken == KtTokens.EXCLEQ -> left != right
        else -> null
    }
}

private fun KtExpression?.pairInteger(
    parameter: VariableDescriptor,
    context: BindingContext,
    pair: List<ZipValue>,
): Int? {
    val operand = KtPsiUtil.deparenthesize(this)
    val access = operand as? KtDotQualifiedExpression ?: return operand?.integerValue(context)
    val receiver = access.receiverExpression as? KtNameReferenceExpression
    val selector = access.selectorExpression as? KtNameReferenceExpression
    val property = selector?.referencedVariable(context)?.run { fqNameSafe.asString() }
    val position = when (property) {
        "kotlin.Pair.first" -> 0
        "kotlin.Pair.second" -> 1
        else -> null
    }
    return position?.let { pair.getOrNull(it)?.expression?.integerValue(context) }
        .takeIf { receiver?.referencedVariable(context)?.original == parameter.original }
}

private fun destinationOrder(step: Step, order: List<KtExpression>, context: BindingContext): List<KtExpression>? {
    val outcomes = order.map { value ->
        when (step) {
            is Step.Transform -> exactMappedValue(step, value, context)
            is Step.FilterType -> selected(step.accepts(value, context), value)
            is Step.Predicate -> selected(step.accepts(value, context), value)
            is Step.Action, Step.Collect, is Step.Distinct, Step.Flatten, is Step.Group, is Step.Minus,
            is Step.Preserve, is Step.Take, Step.WithIndex, is Step.ZipTransform, is Step.Find, is Step.RunningReduce,
            is Step.Capture,
            -> Output.Unknown
        }
    }
    return outcomes.filterIsInstance<Output.Value>().map { it.expression }
        .takeIf { outcomes.none { outcome -> outcome == Output.Unknown } }
}

private fun selected(accept: Boolean?, value: KtExpression): Output = when (accept) {
    true -> Output.Value(value)
    false -> Output.Dropped
    null -> Output.Unknown
}

private fun exactMappedValue(step: Step.Transform, value: KtExpression, context: BindingContext): Output {
    val output = step.alternatives.flatMap { it.results }.distinct().singleOrNull() ?: Output.Unknown
    val mapped = if (output == Output.Input) Output.Value(value) else output
    val result = (mapped as? Output.Value)?.expression
    return when {
        !step.isNullDropping || result == null -> mapped
        result.isNullLiteral() -> Output.Dropped
        result.mayBeNull(context) -> Output.Unknown
        else -> mapped
    }
}

private fun KtExpression.unwrapped(): KtExpression = KtPsiUtil.deparenthesize(this) ?: this

internal fun KtExpression.isNullLiteral(): Boolean {
    val value = KtPsiUtil.deparenthesize(this)
    val expression = if (value is KtBinaryExpressionWithTypeRHS) KtPsiUtil.deparenthesize(value.left) else value
    return expression != null && KtPsiUtil.isNullConstant(expression)
}

internal data class SequenceKey(val value: Any?)

internal fun KtExpression.sequenceKey(context: BindingContext): SequenceKey? {
    val expression = unwrapped()
    val type = expression.getType(context)
    val constant = context[BindingContext.COMPILE_TIME_VALUE, expression]
    return when {
        expression.isNullLiteral() -> {
            SequenceKey(null)
        }
        type != null && constant != null && !constant.isError -> {
            SequenceKey(constant.toConstantValue(type).boxedValue())
        }
        else -> {
            null
        }
    }
}

internal fun KtExpression?.mayBeNull(context: BindingContext): Boolean =
    this?.getType(context)?.let(TypeUtils::isNullableType) != false

internal fun Step.FilterType.accepts(value: KtExpression?, context: BindingContext): Boolean? = when (kind) {
    SequenceCallbacks.TypeTest.REIFIED -> {
        value.matchesType(type, context)
    }
    SequenceCallbacks.TypeTest.JVM_REFERENCE -> {
        if (value != null && value.isNullLiteral()) false else value.matchesType(type?.makeNotNullable(), context)
    }
    SequenceCallbacks.TypeTest.JVM_PRIMITIVE -> {
        false
    }
}

internal fun KtExpression?.matchesType(target: KotlinType?, context: BindingContext): Boolean? {
    val actual = this?.getType(context)
    val typeParameter = target?.run { constructor.declarationDescriptor } as? TypeParameterDescriptor
    val isNullable = actual?.let(TypeUtils::isNullableType) == true
    val isNullAllowed = target?.let(TypeUtils::isNullableType) == true
    return when {
        actual == null || target == null -> {
            null
        }
        this.isNullLiteral() -> {
            isNullAllowed.takeIf { !it || typeParameter == null || target.isMarkedNullable }
        }
        KotlinTypeChecker.DEFAULT.isSubtypeOf(actual, target) -> {
            true
        }
        typeParameter != null -> {
            false.takeIf {
                (!isNullable || !isNullAllowed) && typeParameter.upperBounds.any { bound ->
                    actual.runtimeMatch(bound) == false
                }
            }
        }
        else -> {
            val isClassMatch = actual.runtimeMatch(target)
            isClassMatch.takeIf { !isNullable || isClassMatch == isNullAllowed }
        }
    }
}

private fun KotlinType.jvmClassType(): KotlinType {
    val classifier = constructor.declarationDescriptor
    val kotlinId = classifier?.run { JavaToKotlinClassMap.mapJavaToKotlin(fqNameSafe) }
    return if (classifier != null && kotlinId != null) {
        classifier.builtIns.getBuiltInClassByFqName(kotlinId.asSingleFqName()).defaultType
            .replaceArgumentsWithStarProjections()
    } else {
        this
    }
}

private fun KotlinType.runtimeMatch(target: KotlinType): Boolean? {
    val actual = makeNotNullable()
    val expected = target.makeNotNullable()
    val checker = KotlinTypeChecker.DEFAULT
    return when {
        actual.constructor.declarationDescriptor is TypeParameterDescriptor ||
            expected.constructor.declarationDescriptor is TypeParameterDescriptor -> {
            null
        }
        KotlinBuiltIns.isArray(actual) && KotlinBuiltIns.isArray(expected) -> {
            actual.arrayComponentMatches(expected)
        }
        else -> {
            val erased = actual.replaceArgumentsWithStarProjections()
            val erasedTarget = expected.replaceArgumentsWithStarProjections()
            when {
                checker.isSubtypeOf(erased, erasedTarget) -> true
                erased.constructor.isFinal || erasedTarget.constructor.isFinal &&
                    !checker.isSubtypeOf(erasedTarget, erased) -> false
                else -> null
            }
        }
    }
}

private const val SEQUENCE_TAKE = "kotlin.sequences.take"
private const val ITERABLE_TAKE = "kotlin.collections.take"

internal fun ResolvedCall<*>.takeLimit(context: BindingContext): Int? =
    if (callbackName == SEQUENCE_TAKE || callbackName == ITERABLE_TAKE) {
        arguments().firstOrNull()?.integerValue(context)
    } else {
        null
    }

private fun KotlinType.arrayComponentMatches(target: KotlinType): Boolean? {
    val actual = arguments.singleOrNull()
    val expected = target.arguments.singleOrNull()
    return when {
        expected == null || expected.isStarProjection -> true
        actual == null || actual.isStarProjection || actual.projectionKind == Variance.IN_VARIANCE ||
            expected.projectionKind == Variance.IN_VARIANCE -> null
        else -> actual.type.runtimeMatch(expected.type)
    }
}

internal enum class StreamIteration { CHECK_ONLY, SINGLE, LOOP, MAY_STOP, EXHAUSTIVE }

internal data class MaterializedSequenceValues(
    val expressions: Set<KtExpression>,
    val hasUnresolvedInput: Boolean,
    val ordered: List<KtExpression>? = null,
    val hasUnknownOutput: Boolean = false,
    val nestedExpressions: Set<KtExpression> = emptySet(),
    val origins: SequenceOrigins = SequenceOrigins.EMPTY,
) {
    val hasUnknownElements get() = hasUnresolvedInput || hasUnknownOutput
    val containedExpressions get() = if (nestedExpressions.isEmpty()) expressions else expressions + nestedExpressions

    // An unresolved input with no recorded source is marked, so merging it with a recorded one cannot hide it.
    val recordedOrigins get() = origins.forUnresolved(hasUnresolvedInput)

    // At least one unresolved input or member has no recorded source.
    val hasUnrecordedOrigin get() = hasUnresolvedInput && recordedOrigins.hasUnrecordedInputs ||
        origins.hasUnrecordedMembers
}

// Keep unresolved stream sources separate from the opaque value that can enclose them. The flags record that some
// unresolved input or member came from a source with no expression, e.g. an implicit receiver or a cutoff.
internal data class SequenceOrigins(
    val unresolvedInputs: Set<KtExpression> = emptySet(),
    val unresolvedMembers: Set<KtExpression> = emptySet(),
    val receiverReads: Map<KtExpression, Set<KtNameReferenceExpression?>> = emptyMap(),
    val hasUnrecordedInputs: Boolean = false,
    val hasUnrecordedMembers: Boolean = false,
) {
    companion object {
        val EMPTY = SequenceOrigins()
    }
}

internal operator fun SequenceOrigins.plus(other: SequenceOrigins): SequenceOrigins = when {
    this == SequenceOrigins.EMPTY -> other
    other == SequenceOrigins.EMPTY || this == other -> this
    else -> SequenceOrigins(
        unresolvedInputs = unresolvedInputs + other.unresolvedInputs,
        unresolvedMembers = unresolvedMembers + other.unresolvedMembers,
        receiverReads = (receiverReads.keys + other.receiverReads.keys).associateWith {
            receiverReads[it].orEmpty() + other.receiverReads[it].orEmpty()
        },
        hasUnrecordedInputs = hasUnrecordedInputs || other.hasUnrecordedInputs,
        hasUnrecordedMembers = hasUnrecordedMembers || other.hasUnrecordedMembers,
    )
}

// The origins of a value that may be an unresolved input. With no recorded source, that input is unrecorded.
internal fun SequenceOrigins.forUnresolved(isUnresolved: Boolean): SequenceOrigins =
    if (isUnresolved && unresolvedInputs.isEmpty() && !hasUnrecordedInputs) copy(hasUnrecordedInputs = true) else this

internal fun SequenceOrigins.inputsOnly(): SequenceOrigins = SequenceOrigins(
    unresolvedInputs = unresolvedInputs,
    receiverReads = receiverReads.filterKeys { it in unresolvedInputs },
    hasUnrecordedInputs = hasUnrecordedInputs,
)

internal fun SequenceOrigins.withoutInputs(): SequenceOrigins =
    copy(unresolvedInputs = emptySet(), hasUnrecordedInputs = false)

internal fun SequenceOrigins.capture(read: KtNameReferenceExpression, expressions: Set<KtExpression>): SequenceOrigins {
    val captured = expressions.filterNot { receiverReads[it]?.all { origin -> origin != null } == true }
        .associateWith { expression -> receiverReads[expression].orEmpty().filterNotNull().toSet() + read }
    return copy(receiverReads = receiverReads + captured)
}

internal fun SequenceOrigins.asMembers(): SequenceOrigins = copy(
    unresolvedInputs = emptySet(),
    unresolvedMembers = unresolvedInputs + unresolvedMembers,
    hasUnrecordedInputs = false,
    hasUnrecordedMembers = hasUnrecordedInputs || hasUnrecordedMembers,
)

// A mapper's opaque output can contain its current input without making it an exact emission.
internal fun SequenceOrigins.asOpaqueOutput(
    inputs: Collection<KtExpression>,
    context: BindingContext,
    hasCallbackOutput: Boolean,
): SequenceOrigins {
    if (!hasCallbackOutput) return SequenceOrigins.EMPTY
    val retained = asMembers()
    val candidates = inputs.filter { it.getType(context).canCarryCallback() }.toSet()
    return retained.copy(unresolvedMembers = retained.unresolvedMembers + candidates)
}

internal fun SequenceOrigins.forValue(expression: KtExpression): SequenceOrigins =
    SequenceOrigins(receiverReads = receiverReads[expression]?.let { mapOf(expression to it) }.orEmpty())

internal fun Producer.hasEquivalentPositions(context: BindingContext): Boolean {
    val source = generateSequence(this) { upstream ->
        when (upstream) {
            is Producer.Stage -> upstream.upstream.takeIf { upstream.step.preservesValues() }
            is Producer.Snapshot -> upstream.upstream
            is Producer.Prefetch -> upstream.upstream
            is Producer.Buffer -> upstream.upstream
            is Producer.Values, is Producer.Concatenated, is Producer.Alternatives,
            is Producer.Cyclic, is Producer.Zipped, Producer.Unknown,
            -> null
        }
    }.lastOrNull()
    val positions = source?.exactElements().orEmpty()
    val key = positions.firstOrNull()?.sequenceKey(context)
    return key != null && positions.all { it.sequenceKey(context) == key }
}

private fun Step.preservesValues(): Boolean = when (this) {
    is Step.Take, is Step.Preserve, is Step.Distinct, is Step.Minus, is Step.Predicate, is Step.FilterType,
    is Step.Capture,
    -> true
    is Step.Action, is Step.Transform, is Step.Group, Step.Flatten, Step.WithIndex,
    is Step.ZipTransform, Step.Collect, is Step.Find, is Step.RunningReduce,
    -> false
}

private data class PrefixRead(val producer: SequenceCallbacks.Producer, val limit: Int)
private data class ExactPrefix(val elements: List<KtExpression>, val isComplete: Boolean)

// Traverse only the positions that the caller can retain, even when operands share a producer.
@Suppress("AvoidMutableCollections")
private fun Producer.exactElements(take: Int? = null): List<KtExpression>? {
    val requested = take?.coerceAtLeast(0)
    val limit = requested?.coerceAtMost(MAX_TRACKED_POSITIONS) ?: MAX_TRACKED_POSITIONS
    val cache = mutableMapOf<PrefixRead, ExactPrefix?>()
    val read = DeepRecursiveFunction<PrefixRead, ExactPrefix?> { query ->
        if (query in cache) cache[query] else readPrefix(query).also { cache[query] = it }
    }
    return if (limit == 0) {
        emptyList()
    } else {
        read(PrefixRead(this, limit))
            ?.takeIf { it.isComplete || requested == it.elements.size }
            ?.elements
    }
}

private suspend fun DeepRecursiveScope<PrefixRead, ExactPrefix?>.readPrefix(query: PrefixRead): ExactPrefix? {
    val (producer, left) = query
    return when (producer) {
        is Producer.Values -> {
            val known = producer.elements.take(left).mapNotNull { element ->
                element.expression.takeUnless { element.isSpread || element.isOptional }
            }
            ExactPrefix(known, producer.elements.size <= left)
                .takeIf { !producer.isMutable && known.size == minOf(left, producer.elements.size) }
        }
        is Producer.Concatenated -> {
            val empty: ExactPrefix? = ExactPrefix(emptyList(), isComplete = true)
            producer.inputs.fold(empty) { prefix, input ->
                extendPrefix(prefix, input, left)
            }
        }
        is Producer.Snapshot -> {
            callRecursive(PrefixRead(producer.upstream, left))
        }
        is Producer.Stage -> {
            if (producer.step is Step.Capture) callRecursive(PrefixRead(producer.upstream, left)) else null
        }
        is Producer.Alternatives, is Producer.Buffer, is Producer.Cyclic,
        is Producer.Prefetch, is Producer.Zipped, Producer.Unknown,
        -> {
            null
        }
    }
}

private suspend fun DeepRecursiveScope<PrefixRead, ExactPrefix?>.extendPrefix(
    prefix: ExactPrefix?,
    input: Producer,
    limit: Int,
): ExactPrefix? {
    if (prefix == null || !prefix.isComplete) return prefix
    val remaining = limit - prefix.elements.size
    val part = callRecursive(PrefixRead(input, remaining))
    return if (part == null) {
        prefix.copy(isComplete = false).takeIf { remaining == 0 }
    } else {
        ExactPrefix(prefix.elements + part.elements, part.isComplete)
    }
}

private fun SequenceCallbacks.Producer.Values.seed(): CollectionContents {
    val known = elements.mapNotNull { element -> element.expression.takeUnless { element.isSpread } }
    return CollectionContents(known.toSet(), exactElements(), known.size != elements.size)
}

private fun CollectionContents.producer(): SequenceCallbacks.Producer.Values {
    val known = (ordered ?: elements.toList()).map {
        SequenceCallbacks.Element(expression = it, isSpread = false, origins = origins.forValue(it))
    }
    val opaque = if (hasOpaqueOutput || nestedElements.isNotEmpty()) {
        val members = origins.withoutInputs()
        SequenceCallbacks.Element(
            expression = null,
            isSpread = false,
            opaqueMembers = nestedElements,
            origins = members,
        )
    } else {
        null
    }
    val unknown = SequenceCallbacks.Element(null, isSpread = true, origins = origins.inputsOnly()).takeIf { hasUnknown }
    return SequenceCallbacks.Producer.Values(known + listOfNotNull(opaque, unknown), isMutable = ordered == null)
}

internal typealias SequenceSchedule = CallbackSchedule<KtFunction>

internal const val GENERATE_SEQUENCE = "kotlin.sequences.generateSequence"
internal val SET_RESULT_TYPES = setOf("kotlin.collections.Set")
private const val COLLECTION_PLUS = "kotlin.collections.plus"
private const val SEQUENCE_ZIP = "kotlin.sequences.zip"
private const val SEQUENCE_PLUS = "kotlin.sequences.plus"
private const val ARRAY_TYPE = "kotlin.Array"
internal const val BUILD_LIST = "kotlin.collections.buildList"
internal val COLLECTION_CONCATENATIONS = setOf(COLLECTION_PLUS, "kotlin.collections.plusElement")
internal val COLLECTION_RECEIVER_RESULTS = setOf("kotlin.apply", "kotlin.also")
internal val DESTINATION_MAPPERS = setOf("mapTo", "mapIndexedTo", "mapNotNullTo", "mapIndexedNotNullTo")
private val DESTINATION_PREDICATES = setOf("filterTo", "filterNotTo")
private val BASE_COLLECTION_DESTINATIONS = setOf(
    "kotlin.collections.mapTo",
    "kotlin.collections.mapIndexedTo",
    "kotlin.collections.mapNotNullTo",
    "kotlin.collections.mapIndexedNotNullTo",
    "kotlin.collections.filterTo",
    "kotlin.collections.filterNotTo",
    "kotlin.collections.filterIsInstanceTo",
    "kotlin.collections.toCollection",
    "kotlin.sequences.toCollection",
    "kotlin.sequences.filterTo",
    "kotlin.sequences.filterNotTo",
    "kotlin.sequences.filterIsInstanceTo",
)
private val STREAM_FACTORIES = ELEMENT_CONTAINER_FACTORIES + setOf(
    BUILD_LIST,
    "kotlin.sequences.emptySequence",
    "kotlin.collections.emptyList",
    "kotlin.collections.emptySet",
)
internal val MUTABLE_COLLECTION_COPIES = setOf("kotlin.collections.toMutableList", "kotlin.sequences.toMutableList")
private val MUTABLE_COLLECTION_FACTORIES = setOf(
    "arrayListOf",
    "hashSetOf",
    "linkedSetOf",
    "mutableListOf",
    "mutableSetOf",
)
    .map { "kotlin.collections.$it" }
    .toSet()
private val MUTABLE_FACTORIES = MUTABLE_COLLECTION_FACTORIES + setOf("kotlin.arrayOf", BUILD_LIST)
private val SET_FACTORIES = setOf("setOf", "mutableSetOf", "linkedSetOf", "hashSetOf").map {
    "kotlin.collections.$it"
}.toSet()
private val STREAM_ADAPTERS = setOf(
    "kotlin.sequences.asIterable",
    "kotlin.collections.asSequence",
    "kotlin.sequences.asSequence",
)
private const val INDEXED_MAP = "mapIndexed"
private const val INDEXED_NULL_DROPPING_MAP = "mapIndexedNotNull"
private const val INDEXED_FLAT_MAP = "flatMapIndexed"
private val NULL_DROPPING = sequenceNames("mapNotNull", INDEXED_NULL_DROPPING_MAP)
private val TRANSFORM = sequenceNames("map", INDEXED_MAP) + NULL_DROPPING
private val FLAT_MAP = sequenceNames("flatMap", INDEXED_FLAT_MAP)
private val BUFFERED = sequenceNames(
    "sorted",
    "sortedDescending",
    "sortedBy",
    "sortedByDescending",
    "sortedWith",
    "shuffled",
)
private val GROUPING = sequenceNames("chunked", "windowed", "zipWithNext")
private val RUNNING_FOLDS = sequenceNames("runningFold", "runningFoldIndexed", "scan", "scanIndexed")
private val RUNNING_REDUCTIONS = sequenceNames("runningReduce", "runningReduceIndexed")
private val MAPPING_STAGES = TRANSFORM + FLAT_MAP + RUNNING_REDUCTIONS
private const val SEQUENCE_MINUS = "kotlin.sequences.minus"
private val MINUS_OPERANDS = setOf(SEQUENCE, ARRAY_TYPE, "kotlin.collections.Iterable")
private val PREDICATE_FILTERS = sequenceNames("filter", "filterNot", "filterIndexed")
private val FILTERS = PREDICATE_FILTERS + sequenceNames("filterNotNull", "drop", "dropWhile")

internal fun sequenceNames(vararg names: String): Set<String> = names.map { "kotlin.sequences.$it" }.toSet()

// Resolved eager overloads determine which inputs get iterated and in what order.
internal fun ResolvedCall<*>.consumedStreams(context: BindingContext): List<KtExpression> {
    val name = callbackName
    val receiverType = resultingDescriptor.declaredReceiverType?.fqNameString
    val isLazy = isSequenceStage || name in DEFERRED_CALLS || name in PACKAGING_CALLS || name in LAZY_VIEWS
    val isReceiverConsumed = when {
        isLazy -> false
        name.startsWith("kotlin.sequences.") -> receiverType == SEQUENCE
        name.startsWith("kotlin.collections.") -> receiverType == ITERABLE && canConsumeIterable(context)
        else -> false
    }
    val receiver = if (isReceiverConsumed) listOfNotNull(streamReceiver(context)) else emptyList()
    val arguments = eagerSequenceArguments()
    return if (name == ITERABLE_MINUS) arguments + receiver else receiver + arguments
}

// A collection plus can also consume a sequence exposed through Iterable.
internal fun ResolvedCall<*>.eagerSequenceArguments(): List<KtExpression> {
    val name = callbackName
    return if (name in EAGER_SEQUENCE_ARGUMENTS) {
        valueArguments.filterKeys { parameter ->
            val type = parameter.original.type.fqNameString
            type == SEQUENCE || name == COLLECTION_PLUS && type == ITERABLE
        }.values
            .flatMap { it.arguments }
            .mapNotNull { it.getArgumentExpression() }
    } else {
        emptyList()
    }
}

internal val ResolvedCall<*>.isEagerSequenceConcatenation: Boolean
    get() = callbackName == COLLECTION_PLUS && eagerSequenceArguments().isNotEmpty()

internal val ResolvedCall<*>.isExhaustiveSequenceConsumption: Boolean
    get() = callbackName in COLLECTION_DESTINATIONS || callbackName in EXHAUSTIVE_TERMINALS ||
        eagerSequenceArguments().isNotEmpty()

private val EXHAUSTIVE_TERMINALS = sequenceNames("toList", "toMutableList", "toSet", "toMutableSet", "toHashSet")

internal val COLLECTION_TRANSFORMS = DESTINATION_MAPPERS
    .map { "kotlin.sequences.$it" }
    .toSet()

internal val COLLECTION_DESTINATIONS = BASE_COLLECTION_DESTINATIONS + COLLECTION_TRANSFORMS

private const val ITERABLE_MINUS = "kotlin.collections.minus"
private val EAGER_SEQUENCE_ARGUMENTS = setOf(
    "kotlin.collections.addAll",
    COLLECTION_PLUS,
    "kotlin.collections.plusAssign",
    ITERABLE_MINUS,
    "kotlin.collections.minusAssign",
    "kotlin.collections.removeAll",
    "kotlin.collections.retainAll",
    "kotlin.collections.putAll",
)

private fun ResolvedCall<*>.canConsumeIterable(context: BindingContext): Boolean {
    val count = takeLimit(context)
    return count == null || count > 0
}

private const val ITERABLE = "kotlin.collections.Iterable"
private val LAZY_VIEWS = setOf(
    "kotlin.collections.Iterable.iterator",
    "kotlin.collections.asIterable",
    "kotlin.collections.asSequence",
    "kotlin.collections.withIndex",
    "kotlin.sequences.Sequence.iterator",
)
