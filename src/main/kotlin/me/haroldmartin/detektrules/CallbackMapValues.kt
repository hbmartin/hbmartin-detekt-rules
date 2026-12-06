package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall

internal fun CallableDescriptor.storesMapIndex(): Boolean =
    declaredReceiverType?.isOrExtendsAnyOf(MAP_CLASSES) == true && matchesOrOverrides(MAP_SET)

@Suppress("LongParameterList")
internal fun mapValueTransfers(
    call: ResolvedCall<*>,
    values: CallbackValues,
    receiver: List<CallbackValue>,
    result: CallbackValue,
    arguments: List<KtExpression>,
): Sequence<Transfer> {
    val name = call.callbackName
    val descriptor = call.resultingDescriptor
    val inputs = arguments.asSequence().map(values::node)
    return when {
        name in MAP_FACTORIES -> {
            inputs.map { PairValues(it) to MapValues(result) }
        }
        name in ELEMENT_CONTAINER_FACTORIES -> {
            inputs.map { PairValues(it) to PairValues(result) }
        }
        name in MAP_COPIES -> {
            (receiver.asSequence() + inputs).flatMap { mapCopy(it, result) }
        }
        descriptor.matchesOrOverrides(MAP_PUT_ALL) -> {
            receiver.asSequence().flatMap { destination -> inputs.flatMap { mapCopy(it, destination) } }
        }
        descriptor.storesMapIndex() -> {
            val stored = arguments.getOrNull(1)?.let(values::node)
            receiver.asSequence().mapNotNull { owner -> stored?.let { it to MapValues(owner) } }
        }
        else -> {
            emptySequence()
        }
    }
}

private fun mapCopy(source: CallbackValue, destination: CallbackValue): Sequence<Transfer> =
    sequenceOf(MapValues(source) to MapValues(destination), PairValues(source) to MapValues(destination))

private val MAP_COPIES = setOf("kotlin.collections.toMap", "kotlin.collections.toMutableMap")
private val MAP_SET = setOf("kotlin.collections.MutableMap.put", "kotlin.collections.set")
private val MAP_PUT_ALL = setOf("kotlin.collections.MutableMap.putAll", "kotlin.collections.putAll")
