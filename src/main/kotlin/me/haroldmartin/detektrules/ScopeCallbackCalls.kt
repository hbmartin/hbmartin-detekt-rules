package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.ConstructorDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.typeUtil.makeNotNullable

internal class ScopeCallbackCalls(flow: MutableValueFlow, private val values: CallbackValues) {
    private val context = flow.bindingContext
    private val sources = flow.callbackSources

    fun transfers(expression: KtExpression, call: ResolvedCall<out CallableDescriptor>): Sequence<Transfer> {
        val descriptor = call.resultingDescriptor
        val name = descriptor.original.fqNameSafe.asString()
        val receiver = values.receiver(call.extensionReceiver ?: call.dispatchReceiver)
        val arguments = call.valueArgumentsByIndex.orEmpty().flatMap { it.arguments }
            .mapNotNull { it.getArgumentExpression() }
        val selected = (expression as? KtArrayAccessExpression)?.selectedElements(context)
        val mapMutation = descriptor.mapMutation()
        return when {
            selected != null -> {
                selected.asSequence().map { values.node(it) to values.node(expression) }
            }
            name == BUILD_LIST -> {
                blockTransfers(listOf(values.node(expression)), arguments.lastOrNull(), null)
            }
            name in COLLECTION_DESTINATIONS -> {
                destinationTransfers(expression, call, receiver)
            }
            name in SCOPE_FUNCTIONS -> {
                scopeTransfers(expression = expression, name = name, receiver = receiver, arguments = arguments)
            }
            name in ITERATION_FUNCTIONS -> {
                blockTransfers(receiver, arguments.singleOrNull(), null)
            }
            mapMutation != null -> {
                mapTransfers(
                    expression = expression,
                    receiver = receiver,
                    arguments = arguments,
                    mutation = mapMutation,
                )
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

    private fun destinationTransfers(
        expression: KtExpression,
        call: ResolvedCall<*>,
        receiver: List<CallbackValue>,
    ): Sequence<Transfer> {
        val target = call.destination()?.let(values::node) ?: return emptySequence()
        val output = sources.destinationValues(call, expression)
        val name = call.callbackName.substringAfterLast('.')
        val mapper = call.argumentAt(1).takeIf { name in DESTINATION_MAPPERS }
        val input = call.destinationInput(context)?.let { sources.collectionValues(it, expression) }
        val hasPossibleElements = input == null || input.hasUnknownElements || input.expressions.isNotEmpty()
        val bindings = if (mapper != null && hasPossibleElements) {
            mapperBindings(mapper = mapper, name = name, input = input, receiver = receiver)
        } else {
            emptySequence()
        }
        // An unknown mapper may return its input, so elements with no recorded origin stand for the whole source.
        val fallback = receiver.takeIf { output.hasMissingOrigin }.orEmpty()
        val candidates = output.retainedInputs().map(values::node) + fallback
        return bind(target, values.node(expression)) + bindings +
            candidates.asSequence().flatMap { store(it, target, null) }
    }

    private fun mapperBindings(
        mapper: KtExpression,
        name: String,
        input: MaterializedSequenceValues?,
        receiver: List<CallbackValue>,
    ): Sequence<Transfer> {
        val position = if (name.startsWith("mapIndexed")) 1 else 0
        val elements = input?.expressions.orEmpty().map(values::node) + receiver.map(::Contents)
        return sources.functions(mapper).asSequence().flatMap { function ->
            val descriptor = context[BindingContext.FUNCTION, function]
            val target = descriptor?.valueParameters?.getOrNull(position)?.let { Slot(it.original) }
            bindInputs(elements, target)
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
        val forwarding = when {
            descriptor.matchesOrOverrides(MAP_GET) -> {
                receiver.map(::MapValues)
            }
            descriptor.isRemovingOperation || descriptor.matchesOrOverrides(LIST_GET) -> {
                receiver
            }
            name in REFERENCE_FACTORIES || !name.startsWith(KOTLIN_PACKAGE) -> {
                input + receiver
            }
            else -> {
                emptyList()
            }
        }
        val stores = possibleStores(descriptor = descriptor, name = name, receivers = receiver, arguments = input)
        return stores + if (result != null && descriptor.returnType.canCarryCallback()) {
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
        val input = arguments.takeUnless { descriptor.isRemovingOperation }.orEmpty()
        val inputs = receiver + values.receiver(call.dispatchReceiver) + input.map(values::node)
        val emitted = sources.collectedValues(call)
        val hasLocalReturn = call.calledFunction()?.isLocal == true && descriptor.returnType.canCarryCallback()
        val returned = when {
            emitted != null -> {
                // A mutable copy with a missing origin is unknown to retainedCopyElements instead.
                val isOperandFallback = emitted.hasMissingOrigin && name !in MUTABLE_COLLECTION_COPIES
                emitted.retainedInputs().map(values::node) + receiver.takeIf { isOperandFallback }.orEmpty()
            }
            hasLocalReturn -> {
                inputs + sources.containedFunctions(expression).map { values.node(it.valueExpression) }
            }
            else -> {
                inputs
            }
        }
        val forwarded = returned.asSequence().filter { descriptor.returnType.canCarryCallback() }.map { it to result }
        val retainedInputs = sources.retainedArguments(call)
        val retained = retainedInputs.mapNotNull { argument ->
            val literal = (KtPsiUtil.deparenthesize(argument) as? KtLambdaExpression)?.functionLiteral
            // An extension block's type alone tells us neither that it is retained nor what it runs on.
            val extension = literal?.let { context[BindingContext.FUNCTION, it]?.extensionReceiverParameter }
            values.node(argument).takeIf { extension == null || name == GET_OR_PUT }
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
        val inserted = retained.takeIf { name == GET_OR_PUT }.orEmpty()
        val valueStores = receiver.asSequence().flatMap { owner ->
            inserted.asSequence().map { it to MapValues(owner) }
        }
        val mapValues = mapValueTransfers(
            call = call,
            values = values,
            receiver = receiver,
            result = result,
            arguments = if (name == "kotlin.collections.putAll" && call.eagerSequenceArguments().isNotEmpty()) {
                retainedInputs
            } else {
                arguments
            },
        )
        return forwarded + stores + runCatching + mapValues + valueStores
    }

    private fun mapTransfers(
        expression: KtExpression,
        receiver: List<CallbackValue>,
        arguments: List<KtExpression>,
        mutation: String,
    ): Sequence<Transfer> {
        val key = arguments.firstOrNull().takeIf { mutation in MAP_INSERTIONS }
        val suppliedValue = when (mutation) {
            "putIfAbsent", MERGE -> arguments.getOrNull(1)
            "replace" -> arguments.lastOrNull()
            else -> null
        }
        val mappedValues = if (mutation in MAP_REMAPPERS) {
            sources.functions(arguments.lastOrNull())
                .filterIsInstance<KtDeclarationWithBody>()
                .flatMap { it.resultExpressions(context) }
        } else {
            emptyList()
        }
        val stored = (listOfNotNull(key, suppliedValue) + mappedValues).map(values::node)
        val storedValues = (listOfNotNull(suppliedValue) + mappedValues).map(values::node)
        val stores = receiver.asSequence().flatMap { owner ->
            stored.asSequence().flatMap { store(it, owner, null) } +
                storedValues.asSequence().map { it to MapValues(owner) }
        }
        val returned = receiver + mappedValues.map(values::node) +
            listOfNotNull(suppliedValue?.takeIf { mutation == MERGE }?.let(values::node))
        val result = values.node(expression)
        val forwarded = returned.takeIf { expression.getType(context).canCarryCallback() }.orEmpty()
        return stores + forwarded.asSequence().map { it to result }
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
        name.startsWith(KOTLIN_PACKAGE) && !descriptor.isRetainingOperation -> {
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
        input.asSequence().flatMap { value ->
            sequenceOf(value to target, Contents(target) to Contents(value)) + componentTransfers(value, target)
        }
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

internal fun KotlinType?.canCarryCallback(): Boolean = this?.run {
    val type = makeNotNullable()
    !KotlinBuiltIns.isUnit(type) && !KotlinBuiltIns.isNothing(type) &&
        !KotlinBuiltIns.isPrimitiveType(type) && !KotlinBuiltIns.isString(type)
} != false

private val RECEIVER_RESULTS = setOf("kotlin.apply", "kotlin.also")
private const val KOTLIN_PACKAGE = "kotlin."
private val SCOPE_FUNCTIONS = RECEIVER_RESULTS + setOf("kotlin.let", "kotlin.run", "kotlin.with")
private val ITERATION_FUNCTIONS = setOf("kotlin.collections.forEach", "kotlin.sequences.forEach")
private val REFERENCE_FACTORIES = ELEMENT_CONTAINER_FACTORIES + MAP_FACTORIES + TUPLE_CONSTRUCTORS +
    setOf("kotlin.lazyOf", "kotlin.to", "kotlin.requireNotNull", "kotlin.collections.plus")
private val LIST_GET = setOf("kotlin.collections.List.get")
private val MAP_GET = setOf("kotlin.collections.Map.get")
private const val PLUS_ASSIGN = "kotlin.collections.plusAssign"

internal fun KtBinaryExpression.retainsCompoundOperand(context: BindingContext): Boolean {
    val call = operationReference.getResolvedCall(context)
    return operationToken == KtTokens.PLUSEQ && when (call?.callbackName) {
        PLUS_ASSIGN -> true
        "kotlin.collections.plus" -> context[BindingContext.VARIABLE_REASSIGNMENT, this] == true
        else -> false
    }
}

internal fun KtBinaryExpression.escapingAssignmentOperand(context: BindingContext): KtExpression? {
    val reference = KtPsiUtil.deparenthesize(left) as? KtNameReferenceExpression
    val variable = reference?.referencedVariable(context)
    val property = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    return right.takeIf {
        localBinding(context) == null && property?.isLocal != true &&
            (operationToken == KtTokens.EQ || retainsCompoundOperand(context))
    }
}

// A stdlib call that keeps its arguments in its receiver, such as `add`, `put`, or `+=` on a mutable collection.
internal val CallableDescriptor.isRetainingOperation: Boolean
    get() = matchesOrOverrides(RETAINING_OPERATIONS)

internal val CallableDescriptor.isRemovingOperation: Boolean
    get() = original.fqNameSafe.asString() in REMOVING_OPERATIONS

private val REMOVING_OPERATIONS = setOf(
    "kotlin.collections.minus",
    "kotlin.collections.minusElement",
    "kotlin.sequences.minus",
    "kotlin.sequences.minusElement",
)

private const val GET_OR_PUT = "kotlin.collections.getOrPut"
private const val MERGE = "merge"
private val MAP_INSERTIONS = setOf("putIfAbsent", "compute", "computeIfAbsent", MERGE)
private val MAP_REMAPPERS = setOf("compute", "computeIfAbsent", "computeIfPresent", MERGE)
private val MAP_MUTATIONS = MAP_INSERTIONS + MAP_REMAPPERS + "replace"

private fun CallableDescriptor.mapMutation(): String? = name.asString().takeIf {
    it in MAP_MUTATIONS && matchesOrOverrides(setOf("kotlin.collections.MutableMap.$it"))
}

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
    "kotlin.collections.MutableMap.put",
    "kotlin.collections.MutableMap.putAll",
    "kotlin.collections.addAll",
    "kotlin.collections.fill",
    GET_OR_PUT,
    PLUS_ASSIGN,
    "kotlin.collections.putAll",
    "kotlin.collections.set",
    "kotlin.fill",
)
