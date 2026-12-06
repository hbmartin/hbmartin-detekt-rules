package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

internal data class SequencePipeline(
    val schedule: CallbackSchedule<KtFunction>,
    val elements: Set<KtExpression> = emptySet(),
)

// Keep the producers an iteration runs separate from the values those producers hand to the next stage.
@Suppress("AvoidMutableCollections")
internal class SequenceCallbacks(
    private val context: BindingContext,
    private val functions: (KtExpression) -> Set<KtFunction>,
    private val inputs: (KtExpression) -> Collection<KtExpression>,
) {
    fun pipeline(expression: KtExpression): SequencePipeline {
        val seen = mutableSetOf<KtExpression>()
        val cached = mutableMapOf<KtExpression, SequencePipeline>()
        val walk = DeepRecursiveFunction<KtExpression, SequencePipeline> { source ->
            val value = KtPsiUtil.deparenthesize(source) ?: source
            val known = cached[value]
            if (known != null || !seen.add(value)) {
                known ?: EMPTY_PIPELINE
            } else {
                val call = (value as? KtCallExpression)?.getResolvedCall(context)
                val pipeline = if (call == null) {
                    choices(inputs(value).map { callRecursive(it) })
                } else {
                    fromCall(call, value)
                }
                cached[value] = pipeline
                pipeline
            }
        }
        return walk(expression)
    }

    private suspend fun DeepRecursiveScope<KtExpression, SequencePipeline>.fromCall(
        call: ResolvedCall<*>,
        expression: KtCallExpression,
    ): SequencePipeline = when (val name = call.callbackName) {
        in STREAM_FACTORIES -> {
            val elements = call.valueArguments.values.flatMap { it.arguments }
                .filter { it.getSpreadElement() == null }
                .mapNotNull { it.getArgumentExpression() }
            SequencePipeline(CallbackSchedule.Skip, elements.toSet())
        }
        in STREAM_ADAPTERS -> {
            call.expressionReceiver?.let { callRecursive(it) } ?: EMPTY_PIPELINE
        }
        "kotlin.sequences.flatten" -> {
            val outer = call.expressionReceiver?.let { callRecursive(it) } ?: EMPTY_PIPELINE
            val inner = choices(outer.elements.map { callRecursive(it) })
            SequencePipeline(chainCallbacks(listOf(outer.schedule, inner.schedule)), inner.elements)
        }
        else -> {
            if (call.isSequenceStage) stage(call, name) else choices(inputs(expression).map { callRecursive(it) })
        }
    }

    private suspend fun DeepRecursiveScope<KtExpression, SequencePipeline>.stage(
        call: ResolvedCall<*>,
        name: String,
    ): SequencePipeline {
        val receiver = call.expressionReceiver?.let { callRecursive(it) } ?: EMPTY_PIPELINE
        val otherSources = call.valueArguments.filterKeys { it.original.type.fqNameString == SEQUENCE }
            .values
            .flatMap { it.arguments }
            .mapNotNull { it.getArgumentExpression() }
        val bodies = call.callbackArguments(context).flatMap(functions).distinct()
        val local = bodies.map { body ->
            val invoke = CallbackSchedule.Invoke(body)
            val results = (body as? KtDeclarationWithBody)?.resultExpressions(context).orEmpty()
            when (name) {
                in FLAT_MAP -> {
                    val nested = choices(results.map { callRecursive(it) })
                    SequencePipeline(chainCallbacks(listOf(invoke, nested.schedule)), nested.elements)
                }
                in MAP -> {
                    SequencePipeline(invoke, results.toSet())
                }
                else -> {
                    SequencePipeline(invoke, receiver.elements)
                }
            }
        }
        val step = choices(local)
        val sources = listOf(receiver) + otherSources.map { callRecursive(it) }
        val upstream = choices(sources)
        val elements = if (bodies.isEmpty()) upstream.elements else step.elements
        return SequencePipeline(chainCallbacks(listOf(upstream.schedule, step.schedule)), elements)
    }
}

private fun choices(pipelines: List<SequencePipeline>): SequencePipeline = if (pipelines.isEmpty()) {
    EMPTY_PIPELINE
} else {
    SequencePipeline(
        chooseCallbacks(pipelines.map { it.schedule }),
        pipelines.flatMap { it.elements }.toSet(),
    )
}

private val EMPTY_PIPELINE = SequencePipeline(CallbackSchedule.Skip)

private val STREAM_FACTORIES = ELEMENT_CONTAINER_FACTORIES + "kotlin.sequences.sequenceOf"
private val STREAM_ADAPTERS = setOf("kotlin.sequences.asIterable", "kotlin.collections.asSequence")
private val MAP = setOf("map", "mapNotNull", "mapIndexed", "mapIndexedNotNull").map { "kotlin.sequences.$it" }.toSet()
private val FLAT_MAP = setOf("kotlin.sequences.flatMap", "kotlin.sequences.flatMapIndexed")

internal fun ResolvedCall<*>.streamReceiver(): KtExpression? = expressionReceiver.takeIf {
    callbackName in SEQUENCE_TERMINALS ||
        callbackName in ITERABLE_TERMINALS && resultingDescriptor.declaredReceiverType?.fqNameString == ITERABLE
}

private const val ITERABLE = "kotlin.collections.Iterable"
private val SEQUENCE_TERMINALS = setOf(
    "all", "any", "associate", "associateBy", "associateWith", "average", "contains", "count", "elementAt",
    "elementAtOrElse", "elementAtOrNull", "find", "findLast", "first", "firstNotNullOf", "firstNotNullOfOrNull",
    "firstOrNull", "fold", "foldIndexed", "forEach", "forEachIndexed", "groupBy", "indexOf", "indexOfFirst",
    "indexOfLast", "joinTo", "joinToString", "last", "lastIndexOf", "lastOrNull", "max", "maxByOrNull", "maxOrNull",
    "min", "minByOrNull", "minOrNull", "none", "partition", "reduce", "reduceIndexed", "reduceOrNull", "single",
    "singleOrNull", "sum", "sumOf", "toCollection", "toHashSet", "toList", "toMap", "toMutableList", "toMutableSet",
    "toSet", "unzip",
).map { "kotlin.sequences.$it" }.toSet()

private val ITERABLE_TRANSFORMS = listOf(
    "map",
    "mapNotNull",
    "mapIndexed",
    "filter",
    "filterNot",
    "filterNotNull",
    "flatMap",
)
private val ITERABLE_TERMINALS = (SEQUENCE_TERMINALS.map { it.substringAfterLast('.') } + ITERABLE_TRANSFORMS)
    .map { "kotlin.collections.$it" }
    .toSet()
