package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.ConstructorDescriptor
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.typeUtil.makeNotNullable

internal class ScopeCallbackCalls(flow: MutableValueFlow, private val values: CallbackValues) {
    private val context = flow.bindingContext

    fun transfers(expression: KtExpression, call: ResolvedCall<out CallableDescriptor>): Sequence<Transfer> {
        val descriptor = call.resultingDescriptor
        val name = descriptor.original.fqNameSafe.asString()
        val receiver = values.receiver(call.extensionReceiver ?: call.dispatchReceiver)
        val arguments = call.valueArgumentsByIndex.orEmpty().flatMap { it.arguments }
            .mapNotNull { it.getArgumentExpression() }
        val selected = (expression as? KtArrayAccessExpression)?.selectedElements(context)
        return when {
            selected != null -> {
                selected.asSequence().map { values.node(it) to values.node(expression) }
            }
            name in SCOPE_FUNCTIONS -> {
                scopeTransfers(expression = expression, name = name, receiver = receiver, arguments = arguments)
            }
            name in ITERATION_FUNCTIONS -> {
                blockTransfers(receiver, arguments.singleOrNull(), null)
            }
            else -> {
                callTransfers(
                    expression = expression,
                    call = call,
                    receiver = receiver,
                    arguments = arguments,
                    name = name,
                )
            }
        }
    }

    private fun scopeTransfers(
        expression: KtExpression,
        name: String,
        receiver: List<CallbackValue>,
        arguments: List<KtExpression>,
    ): Sequence<Transfer> {
        val input = if (name == "kotlin.with") arguments.firstOrNull()?.let(values::identities).orEmpty() else receiver
        val isReceiverResult = name in RECEIVER_RESULTS
        val result = values.node(expression)
        return blockTransfers(input, arguments.lastOrNull(), result.takeUnless { isReceiverResult }) +
            if (isReceiverResult) bindInputs(receiver, result) else emptySequence()
    }

    private fun blockTransfers(
        input: List<CallbackValue>,
        argument: KtExpression?,
        result: CallbackValue?,
    ): Sequence<Transfer> = when (val block = KtPsiUtil.deparenthesize(argument)) {
        is KtLambdaExpression -> bindInputs(input, context[BindingContext.FUNCTION, block.functionLiteral]?.scopeInput)
        is KtCallableReferenceExpression -> referenceTransfers(input, block, result)
        else -> emptySequence()
    }

    private fun referenceTransfers(
        input: List<CallbackValue>,
        reference: KtCallableReferenceExpression,
        result: CallbackValue?,
    ): Sequence<Transfer> {
        val call = reference.callableReference.getResolvedCall(context) ?: return emptySequence()
        val receiver = values.receiver(call.extensionReceiver ?: call.dispatchReceiver)
        val descriptor = call.resultingDescriptor
        val name = descriptor.original.fqNameSafe.asString()
        // Like a call, a reference can return what it is given, e.g. `::listOf` or `::lazyOf`, unless it removes it.
        val forwarding = if (name in REMOVING_OPERATIONS) receiver else input + receiver
        val stores = possibleStores(descriptor = descriptor, name = name, receivers = receiver, arguments = input)
        return stores + if (result != null && descriptor.returnType.canCarry()) {
            forwarding.asSequence().map { it to result }
        } else {
            emptySequence()
        }
    }

    private fun callTransfers(
        expression: KtExpression,
        call: ResolvedCall<out CallableDescriptor>,
        receiver: List<CallbackValue>,
        arguments: List<KtExpression>,
        name: String,
    ): Sequence<Transfer> {
        val descriptor = call.resultingDescriptor
        val result = values.node(expression)
        val inputs = receiver + values.receiver(call.dispatchReceiver) + arguments.map(values::node)
        val forwarded = inputs.asSequence().filter { descriptor.returnType.canCarry() }.map { it to result }
        val retained = arguments.flatMap { argument ->
            val literal = (KtPsiUtil.deparenthesize(argument) as? KtLambdaExpression)?.functionLiteral
            when {
                name == "kotlin.collections.getOrPut" && literal != null -> {
                    literal.resultExpressions(context).map(values::node)
                }
                // An extension block's type alone tells us neither that it is retained nor what it runs on.
                literal != null && context[BindingContext.FUNCTION, literal]?.extensionReceiverParameter != null -> {
                    emptyList()
                }
                else -> {
                    listOf(values.node(argument))
                }
            }
        }
        val dispatch = values.receiver(call.dispatchReceiver).filterNot { it in receiver }
        val stores = possibleStores(
            descriptor = descriptor,
            name = name,
            receivers = receiver,
            arguments = dispatch + retained,
        )
        val runCatching = if (name == "kotlin.runCatching" && call.extensionReceiver != null) {
            blockTransfers(receiver, arguments.singleOrNull(), null)
        } else {
            emptySequence()
        }
        return forwarded + stores + runCatching
    }

    private fun possibleStores(
        descriptor: CallableDescriptor,
        name: String,
        receivers: List<CallbackValue>,
        arguments: List<CallbackValue>,
    ): Sequence<Transfer> = when {
        descriptor is ConstructorDescriptor -> {
            emptySequence()
        }
        name.startsWith(KOTLIN_PACKAGE) && !descriptor.matchesOrOverrides(RETAINING_OPERATIONS) -> {
            emptySequence()
        }
        name.startsWith(KOTLIN_PACKAGE) -> {
            receivers.asSequence().flatMap { owner ->
                arguments.asSequence().filterNot { it in receivers }.flatMap { store(it, owner, null) }
            }
        }
        else -> {
            val inputs = (receivers + arguments).distinct()
            inputs.asSequence().flatMap { owner ->
                inputs.asSequence().filterNot { it == owner }.flatMap { store(it, owner, null) }
            }
        }
    }
}

private fun bindInputs(input: List<CallbackValue>, target: CallbackValue?): Sequence<Transfer> =
    if (target == null || input.size <= 1) {
        bind(input.singleOrNull(), target)
    } else {
        input.asSequence().flatMap { value -> sequenceOf(value to target, Contents(target) to Contents(value)) }
    }

// Null means the index or factory is unknown. An out-of-bounds constant has no resulting element.
private fun KtArrayAccessExpression.selectedElements(context: BindingContext): List<KtExpression>? {
    val receiver = KtPsiUtil.deparenthesize(arrayExpression) as? KtCallExpression
    val index = indexExpressions.singleOrNull()?.integerValue(context)
    return receiver?.takeIf { call ->
        val name = call.resolvedDescriptor(context)?.run { original.fqNameSafe.asString() }
        index != null && name == "kotlin.arrayOf" && call.valueArguments.all { it.getSpreadElement() == null }
    }?.let { listOfNotNull(it.valueArguments.getOrNull(index ?: -1)?.getArgumentExpression()) }
}

internal fun KtExpression.integerValue(context: BindingContext): Int? {
    val expression = KtPsiUtil.deparenthesize(this) ?: return null
    return expression.getType(context)?.let { context[BindingContext.COMPILE_TIME_VALUE, expression]?.getValue(it) }
        as? Int
}

private fun KotlinType?.canCarry(): Boolean = this?.run {
    val type = makeNotNullable()
    !KotlinBuiltIns.isUnit(type) && !KotlinBuiltIns.isNothing(type) &&
        !KotlinBuiltIns.isPrimitiveType(type) && !KotlinBuiltIns.isString(type)
} != false

private val RECEIVER_RESULTS = setOf("kotlin.apply", "kotlin.also")
private const val KOTLIN_PACKAGE = "kotlin."
private val SCOPE_FUNCTIONS = RECEIVER_RESULTS + setOf("kotlin.let", "kotlin.run", "kotlin.with")
private val ITERATION_FUNCTIONS = setOf("kotlin.collections.forEach", "kotlin.sequences.forEach")
private val REMOVING_OPERATIONS = setOf(
    "kotlin.collections.minus",
    "kotlin.collections.minusElement",
    "kotlin.sequences.minus",
    "kotlin.sequences.minusElement",
)

// The JDK default methods on `MutableMap`, such as `putIfAbsent`, are listed under the member names K1 is expected to
// give them. Test snippets cannot resolve them, so those entries are not covered by tests.
private val RETAINING_OPERATIONS = setOf(
    "kotlin.Array.fill",
    "kotlin.Array.set",
    "kotlin.collections.ArrayDeque.addFirst",
    "kotlin.collections.ArrayDeque.addLast",
    "kotlin.collections.MutableCollection.add",
    "kotlin.collections.MutableCollection.addAll",
    "kotlin.collections.MutableList.add",
    "kotlin.collections.MutableList.addAll",
    "kotlin.collections.MutableList.set",
    "kotlin.collections.MutableListIterator.add",
    "kotlin.collections.MutableListIterator.set",
    "kotlin.collections.MutableMap.MutableEntry.setValue",
    "kotlin.collections.MutableMap.compute",
    "kotlin.collections.MutableMap.computeIfAbsent",
    "kotlin.collections.MutableMap.computeIfPresent",
    "kotlin.collections.MutableMap.merge",
    "kotlin.collections.MutableMap.put",
    "kotlin.collections.MutableMap.putAll",
    "kotlin.collections.MutableMap.putIfAbsent",
    "kotlin.collections.MutableMap.replace",
    "kotlin.collections.addAll",
    "kotlin.collections.fill",
    "kotlin.collections.getOrPut",
    "kotlin.collections.plusAssign",
    "kotlin.collections.putAll",
    "kotlin.collections.set",
    "kotlin.fill",
)
