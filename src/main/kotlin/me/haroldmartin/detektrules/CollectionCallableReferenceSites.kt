@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaCallableReferenceCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.signatures.KaFunctionSignature
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.types.Variance

// Resolves bound and unbound callable references directly via `KaCallableReferenceCall` rather than guessing by arity,
// aligns the receiver to the callable's declared receiver classifier, and projects into context, parameter, and return
// slots.
internal class CollectionCallableReferenceSites(private val sites: CollectionSignatureSites) {
    private data class ReceiverProjection(
        val input: KaType,
        val aligned: CoveredPositions,
        val upperAligned: CoveredPositions,
        val actualInput: KaType?,
    )

    private data class SlotLayout(val contextCount: Int, val paramStart: Int, val returnSlot: Int)

    fun resolve(reference: KtCallableReferenceExpression): CoveredPositions =
        with(sites.types.session) { resolveReference(reference) }

    private fun KaSession.resolveReference(reference: KtCallableReferenceExpression): CoveredPositions {
        val receiver = reference.receiverExpression ?: return CoveredPositions.EMPTY
        val call = reference.resolveCall()
        val input = call?.let { callableReceiverTemplate(it.symbol) }
        val refType = reference.expressionType?.unwrap() as? KaClassType
        return if (call == null || input == null || refType == null) {
            CoveredPositions.EMPTY
        } else {
            project(reference = reference, receiver = receiver, call = call, input = input, refType = refType)
        }
    }

    @Suppress("LongParameterList")
    private fun KaSession.project(
        reference: KtCallableReferenceExpression,
        receiver: KtExpression,
        call: KaCallableReferenceCall<*, *>,
        input: KaType,
        refType: KaClassType,
    ): CoveredPositions {
        val isUnbound = call.extensionReceiver == null && call.dispatchReceiver == null
        val contextCount = (refType as? KaFunctionType)?.run { contextParameterTypes.size } ?: 0
        val layout = SlotLayout(
            contextCount = contextCount,
            paramStart = contextCount + if (isUnbound) 1 else 0,
            returnSlot = refType.typeArguments.lastIndex,
        )
        if (layout.returnSlot < layout.paramStart) return CoveredPositions.EMPTY
        val receiverSlotType = if (isUnbound) refType.argumentType(layout.contextCount) else null
        val actualReceiverType = resolveActualReceiverType(
            call = call,
            receiver = receiver,
            receiverSlotType = receiverSlotType,
        )
        val unboundCovered = if (isUnbound) {
            writtenReceiverPaths(reference, receiver, receiverSlotType?.unwrap() as? KaClassType)
        } else {
            CoveredPositions.EMPTY
        }
        val receiverParts = if (isUnbound) {
            listOf(CollectionTypeAlignment.Part(actualReceiverType, unboundCovered))
        } else {
            sites.branchParts(receiver)
        }
        val projection = receiverProjection(
            call = call,
            actualReceiverType = actualReceiverType,
            input = input,
            parts = receiverParts,
            isUnbound = isUnbound,
        )
        val slots = projectCallableSlots(call = call, refType = refType, projection = projection, layout = layout)
        val unbound = if (isUnbound) listOf(unboundCovered.prepend(listOf(layout.contextCount))) else emptyList()
        return CoveredPositions.merge(unbound + slots)
    }

    private fun resolveActualReceiverType(
        call: KaCallableReferenceCall<*, *>,
        receiver: KtExpression,
        receiverSlotType: KaType?,
    ): KaType? = receiverSlotType
        ?: (call.extensionReceiver ?: call.dispatchReceiver)?.type
        ?: sites.effectiveType(receiver)

    private fun receiverProjection(
        call: KaCallableReferenceCall<*, *>,
        actualReceiverType: KaType?,
        input: KaType,
        parts: List<CollectionTypeAlignment.Part>,
        isUnbound: Boolean,
    ): ReceiverProjection {
        val actualInput = call.signature.receiverType ?: actualReceiverType
        val aligned = alignReceiver(
            call = call,
            actualReceiverType = actualReceiverType,
            input = input,
            parts = parts,
            isBound = !isUnbound,
        )
        val upperAligned = if (isUnbound) {
            CoveredPositions.EMPTY
        } else {
            sites.types.alignCapturedUpperParts(parts = parts, input = input, expectedInput = actualInput)
        }
        return ReceiverProjection(
            input = input,
            aligned = aligned,
            upperAligned = upperAligned,
            actualInput = actualInput,
        )
    }

    private fun KaSession.projectCallableSlots(
        call: KaCallableReferenceCall<*, *>,
        refType: KaClassType,
        projection: ReceiverProjection,
        layout: SlotLayout,
    ): List<CoveredPositions> = buildList {
        val contexts = (call.symbol as? KaFunctionSymbol)?.contextParameters.orEmpty()
        if (contexts.size == layout.contextCount) {
            contexts.forEachIndexed { index, param ->
                add(projectSlotCovered(projection, param.returnType, Variance.IN_VARIANCE).prepend(listOf(index)))
            }
        }
        val paramTemplates = callableParamTemplates(
            call = call,
            refType = refType,
            paramStart = layout.paramStart,
            returnSlot = layout.returnSlot,
        )
        paramTemplates.forEachIndexed { index, template ->
            val slot = layout.paramStart + index
            add(projectSlotCovered(projection, template, Variance.IN_VARIANCE).prepend(listOf(slot)))
        }
        val returnCovered = projectSlotCovered(projection, call.symbol.returnType, Variance.OUT_VARIANCE)
        add(returnCovered.prepend(listOf(layout.returnSlot)))
    }

    private fun projectSlotCovered(
        projection: ReceiverProjection,
        template: KaType,
        initialPolarity: Variance,
    ): CoveredPositions {
        val base = sites.types.projectCovered(
            input = projection.input,
            covered = projection.aligned,
            template = template,
            actualInput = projection.actualInput,
            initialPolarity = initialPolarity,
        )
        return if (projection.upperAligned.isEmpty) {
            base
        } else {
            val upper = sites.types.projectCovered(
                input = projection.input,
                covered = projection.upperAligned,
                template = template,
                actualInput = projection.actualInput,
                initialPolarity = initialPolarity,
                initialCoord = CollectionCapturedVariance.CapturedCoord.UPPER,
            )
            CoveredPositions.merge(listOf(base, upper))
        }
    }

    private fun alignReceiver(
        call: KaCallableReferenceCall<*, *>,
        actualReceiverType: KaType?,
        input: KaType,
        parts: List<CollectionTypeAlignment.Part>,
        isBound: Boolean,
    ): CoveredPositions {
        val targetReceiver = call.signature.receiverType
        val inputClass = sites.types.expand(input.unwrap()) as? KaClassType
        val expected = targetReceiver
            ?: if (isBound) inputClass?.let { sites.types.supertypeView(actualReceiverType, it.classId) } else null
        return when {
            expected != null -> {
                sites.types.alignParts(parts, expected)
            }

            inputClass != null -> {
                CoveredPositions.merge(
                    parts.map { sites.types.alignToClassifier(it.source, inputClass.classId, it.covered) },
                )
            }

            else -> {
                CoveredPositions.merge(parts.map { it.covered })
            }
        }
    }

    // The written arguments of the type on the left of an unbound reference, walking inner-to-outer qualifiers and
    // expanding typealias parameters and sibling star bounds into the expanded type's coordinates.
    private fun KaSession.writtenReceiverPaths(
        reference: KtCallableReferenceExpression,
        receiver: KtExpression,
        expanded: KaClassType?,
    ): CoveredPositions {
        val receiverType = reference.receiverType?.unwrap() as? KaClassType
        val written = receiverType?.abbreviation ?: receiverType
        val typeArgs = generateSequence(receiver) { (it as? KtQualifiedExpression)?.receiverExpression }
            .map { (it as? KtQualifiedExpression)?.selectorExpression ?: it }
            .flatMap { (it as? KtCallExpression)?.typeArguments.orEmpty() }
            .toList()
        val nested = typeArgs.map { sites.writtenPaths(it.typeReference) }
        val covered = written?.let { sites.types.argumentsCovered(written = it, covered = nested) }
            ?: CoveredPositions.merge(nested.mapIndexed { index, paths -> paths.prepend(listOf(index)) })
        return sites.types.withSiblingStars(expanded, covered)
    }
}

private fun KaSession.callableParamTemplates(
    call: KaCallableReferenceCall<*, *>,
    refType: KaClassType,
    paramStart: Int,
    returnSlot: Int,
): List<KaType> {
    val valueParams = (call.symbol as? KaFunctionSymbol)?.valueParameters.orEmpty()
    val slotCount = returnSlot - paramStart
    val varargCount = valueParams.count { it.isVararg }
    return when {
        varargCount == 0 && valueParams.size == slotCount -> {
            valueParams.map { it.returnType }
        }

        varargCount == 0 && valueParams.count { !it.hasDefaultValue } == slotCount -> {
            valueParams.filterNot { it.hasDefaultValue }.map { it.returnType }
        }

        varargCount == 1 && valueParams.none { it.hasDefaultValue } -> {
            varargParamTemplates(
                call = call,
                valueParams = valueParams,
                refType = refType,
                paramStart = paramStart,
                slotCount = slotCount,
            )
        }

        else -> {
            emptyList()
        }
    }
}

@Suppress("LongParameterList")
private fun KaSession.varargParamTemplates(
    call: KaCallableReferenceCall<*, *>,
    valueParams: List<KaValueParameterSymbol>,
    refType: KaClassType,
    paramStart: Int,
    slotCount: Int,
): List<KaType> {
    val fixedCount = valueParams.size - 1
    val varargIndex = valueParams.indexOfFirst { it.isVararg }
    val varargParam = if (slotCount < fixedCount) null else valueParams.getOrNull(varargIndex)
    if (varargParam == null) return emptyList()
    val isArraySlot = slotCount == valueParams.size && isUnadaptedVararg(
        call = call,
        refType = refType,
        slotIndex = paramStart + varargIndex,
        varargIndex = varargIndex,
    )
    return if (isArraySlot) {
        val arrayTemplate = varargParam.varargArrayType ?: varargParam.returnType
        valueParams.mapIndexed { index, param -> if (index == varargIndex) arrayTemplate else param.returnType }
    } else {
        val expandedCount = slotCount - fixedCount
        buildList {
            valueParams.forEachIndexed { index, param ->
                if (index == varargIndex) {
                    repeat(expandedCount) { add(param.returnType) }
                } else {
                    add(param.returnType)
                }
            }
        }
    }
}

private fun KaSession.isUnadaptedVararg(
    call: KaCallableReferenceCall<*, *>,
    refType: KaClassType,
    slotIndex: Int,
    varargIndex: Int,
): Boolean {
    if ((refType as? KaFunctionType)?.isReflectType == true) return true
    val slotType = refType.argumentType(slotIndex)
    val elemType = (call.signature as? KaFunctionSignature<*>)?.valueParameters?.getOrNull(varargIndex)?.returnType
    return slotType != null && elemType != null && !slotType.isSubtypeOf(elemType)
}
