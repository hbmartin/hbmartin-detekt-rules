package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe

// A nested callable contributes its effects when it can run, or when the result retains it for later execution.
internal class CallbackExecution(
    private val root: KtFunctionLiteral,
    private val flow: MutableValueFlow,
    private val values: CallbackValues,
    transfers: (Collection<KtExpression>) -> Sequence<Transfer>,
) {
    private val bindingContext = flow.bindingContext
    private val bodies = root.bodyExpression?.let { body ->
        (sequenceOf(body) + body.collectDescendantsOfType<KtExpression>().asSequence())
            .groupBy { it.parents.filterIsInstance<KtFunction>().firstOrNull() ?: root }
    }.orEmpty()
    private val calls = bodies.mapValues { (_, expressions) ->
        expressions.filterIsInstance<KtCallExpression>().flatMap { it.invokedBodies() }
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

    private fun KtCallExpression.invokedBodies(): List<KtFunction> {
        val call = getResolvedCall(bindingContext) ?: return emptyList()
        val descriptor = call.resultingDescriptor.original
        val called = DescriptorToSourceUtils.descriptorToDeclaration(descriptor) as? KtNamedFunction
        val callee = (calleeExpression as? KtNameReferenceExpression)?.takeIf { call is VariableAsFunctionResolvedCall }
        val invokedValue = callee?.callableBodies().orEmpty()
        val name = descriptor.fqNameSafe.asString()
        val arguments = valueArguments.filter { argument ->
            name in IMMEDIATE_CALLBACK_CALLS || returnsResultOf(argument, bindingContext)
        }
        val isEmptyRepeat = name == "kotlin.repeat" &&
            valueArguments.firstOrNull()?.getArgumentExpression()?.integerValue(bindingContext)?.let { it <= 0 } == true
        return listOfNotNull(called?.takeIf { it in bodies }) + invokedValue + arguments
            .filterNot { isEmptyRepeat }
            .flatMap { it.getArgumentExpression().callableBodies() }
    }

    private fun KtExpression?.callableBodies(): Set<KtFunction> {
        val start = this ?: return emptySet()
        return buildSet {
            val found = this
            buildSet<KtExpression> {
                val visit = DeepRecursiveFunction<KtExpression, Unit> { expression ->
                    val value = KtPsiUtil.deparenthesize(expression) ?: expression
                    if (add(value)) {
                        when (value) {
                            is KtLambdaExpression -> {
                                found.add(value.functionLiteral)
                            }
                            is KtNamedFunction -> {
                                found.add(value)
                            }
                            is KtCallableReferenceExpression -> {
                                val descriptor = value.resolvedDescriptor(bindingContext)?.original
                                val function = descriptor?.let(DescriptorToSourceUtils::descriptorToDeclaration)
                                (function as? KtNamedFunction)?.takeIf { it in bodies }?.let(found::add)
                            }
                            is KtNameReferenceExpression -> {
                                val variable = value.referencedVariable(bindingContext)
                                variable?.let { flow.callbackReferences(value.containingKtFile).definitions(value, it) }
                                    .orEmpty()
                                    .mapNotNull { it.boundValue() }
                                    .forEach { callRecursive(it) }
                            }
                            else -> {}
                        }
                    }
                }
                visit(start)
            }
        }
    }
}

private fun KtFunction.retainedValue(): KtExpression =
    parent?.parent?.parent as? KtObjectLiteralExpression ?: valueExpression

private val IMMEDIATE_CALLBACK_CALLS = setOf(
    "kotlin.also",
    "kotlin.apply",
    "kotlin.repeat",
    "kotlin.runCatching",
    "kotlin.collections.forEach",
    "kotlin.sequences.forEach",
)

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
