package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

// A nested callable contributes its effects when it can run, or when the result retains it for later execution.
internal class CallbackExecution(
    private val root: KtFunctionLiteral,
    flow: MutableValueFlow,
    private val values: CallbackValues,
    transfers: (Collection<KtExpression>) -> Sequence<Transfer>,
) {
    private val bindingContext = flow.bindingContext
    private val sources = flow.callbackSources()
    private val bodies = root.bodyExpression?.let { body ->
        (sequenceOf(body) + body.collectDescendantsOfType<KtExpression>().asSequence())
            .groupBy { it.parents.filterIsInstance<KtFunction>().firstOrNull() ?: root }
    }.orEmpty()
    private val calls = bodies.mapValues { (_, expressions) ->
        expressions.flatMap { expression ->
            when (expression) {
                is KtCallExpression -> {
                    expression.getResolvedCall(bindingContext)?.let { sources.schedule(it, expression) }
                }
                is KtForExpression -> {
                    expression.loopRange?.let(sources::iteration)
                }
                else -> {
                    null
                }
            }?.invokedBodies().orEmpty().filter { it in bodies }
        }
    }
    private val edges = bodies.mapValues { (_, expressions) ->
        lazy(LazyThreadSafetyMode.NONE) { transfers(expressions).toList() }
    }

    fun graph(targets: Set<CallbackValue>): CallbackGraph {
        val expand = DeepRecursiveFunction<Set<KtFunction>, CallbackGraph> { seeds ->
            val active = activeBodies(seeds)
            val graph = CallbackGraph(active.asSequence().flatMap { edges[it]?.value.orEmpty() })
            val retained = graph.sourcesOf(targets)
            val deferred = bodies.keys.filter { it !in active && values.node(it.retainedValue()) in retained }
            if (deferred.isEmpty()) graph else callRecursive(active + deferred)
        }
        return expand(setOf(root))
    }

    private fun activeBodies(seeds: Set<KtFunction>): Set<KtFunction> = buildSet {
        val activate = DeepRecursiveFunction<KtFunction, Unit> { callable ->
            if (add(callable)) {
                calls[callable].orEmpty().forEach { callRecursive(it) }
            }
        }
        seeds.forEach { activate(it) }
    }
}

private fun CallbackSchedule<KtFunction>.invokedBodies(): Set<KtFunction> = buildSet {
    val found = this
    buildSet<CallbackSchedule<KtFunction>> {
        val walk = DeepRecursiveFunction<CallbackSchedule<KtFunction>, Unit> { schedule ->
            if (add(schedule)) {
                when (schedule) {
                    is CallbackSchedule.Invoke -> found.add(schedule.body)
                    is CallbackSchedule.Choice -> schedule.options.forEach { callRecursive(it) }
                    is CallbackSchedule.Chain -> schedule.steps.forEach { callRecursive(it) }
                    is CallbackSchedule.Repeat -> callRecursive(schedule.iteration)
                    CallbackSchedule.Skip, CallbackSchedule.Pending -> Unit
                }
            }
        }
        walk(this@invokedBodies)
    }
}

private fun KtFunction.retainedValue(): KtExpression =
    parent?.parent?.parent as? KtObjectLiteralExpression ?: valueExpression

internal class CallbackGraph(edges: Sequence<Transfer>) {
    private val distinct = edges.filter { (source, destination) -> source != destination }.distinct().toList()
    private val successors = distinct.groupBy({ it.first }, { it.second })

    fun sourcesOf(targets: Set<CallbackValue>): Set<CallbackValue> {
        val predecessors = distinct.groupBy({ it.second }, { it.first })
        return buildSet {
            val visit = DeepRecursiveFunction<CallbackValue, Unit> { current ->
                if (add(current)) predecessors[current].orEmpty().forEach { callRecursive(it) }
            }
            targets.forEach { visit(it) }
        }
    }

    fun reaches(source: CallbackValue, targets: Set<CallbackValue>, signature: CallbackSignature? = null): Boolean {
        buildSet<CallbackValue> {
            val visit = DeepRecursiveFunction<CallbackValue, Boolean> { current ->
                val type = (current as? StoredIn)?.type
                val isCarrier = type == null || signature?.canBeExposedBy(type) != false
                isCarrier &&
                    (current in targets || add(current) && successors[current].orEmpty().any { callRecursive(it) })
            }
            return visit(source)
        }
    }
}
