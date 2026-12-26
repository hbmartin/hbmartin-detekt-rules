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
    fun resolve(reference: KtCallableReferenceExpression): CoveredPositions =
        with(sites.flow.session) { resolveReference(reference) }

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
        val paramStart = contextCount + if (isUnbound) 1 else 0
        val returnSlot = refType.typeArguments.lastIndex
        if (returnSlot < paramStart) return CoveredPositions.EMPTY
        val receiverSlotType = if (isUnbound) refType.argumentType(contextCount) else null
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
        val aligned = alignReceiver(
            call = call,
            actualReceiverType = actualReceiverType,
            input = input,
            parts = receiverParts,
            isBound = !isUnbound,
        )
        val actualInput = call.signature.receiverType ?: actualReceiverType
        val upperAligned = alignBoundCapturedUpper(
            isUnbound = isUnbound,
            parts = receiverParts,
            input = input,
            expectedInput = actualInput,
        )
        val slots = projectCallableSlots(
            call = call,
            refType = refType,
            input = input,
            aligned = aligned,
            upperAligned = upperAligned,
            actualInput = actualInput,
            contextCount = contextCount,
            paramStart = paramStart,
            returnSlot = returnSlot,
        )
        val unbound = if (isUnbound) listOf(unboundCovered.prepend(listOf(contextCount))) else emptyList()
        return CoveredPositions.merge(unbound + slots)
    }

    private fun resolveActualReceiverType(
        call: KaCallableReferenceCall<*, *>,
        receiver: KtExpression,
        receiverSlotType: KaType?,
    ): KaType? = receiverSlotType
        ?: (call.extensionReceiver ?: call.dispatchReceiver)?.type
        ?: sites.effectiveType(receiver)

    private fun alignBoundCapturedUpper(
        isUnbound: Boolean,
        parts: List<CollectionTypeAlignment.Part>,
        input: KaType,
        expectedInput: KaType?,
    ): CoveredPositions = if (isUnbound) {
        CoveredPositions.EMPTY
    } else {
        sites.calls.alignCapturedUpperParts(parts = parts, input = input, expectedInput = expectedInput)
    }

    @Suppress("LongParameterList")
    private fun KaSession.projectCallableSlots(
        call: KaCallableReferenceCall<*, *>,
        refType: KaClassType,
        input: KaType,
        aligned: CoveredPositions,
        upperAligned: CoveredPositions,
        actualInput: KaType?,
        contextCount: Int,
        paramStart: Int,
        returnSlot: Int,
    ): List<CoveredPositions> = buildList {
        val contexts = (call.symbol as? KaFunctionSymbol)?.contextParameters.orEmpty()
        if (contexts.size == contextCount) {
            contexts.forEachIndexed { index, param ->
                add(
                    projectSlotCovered(
                        input = input,
                        aligned = aligned,
                        upperAligned = upperAligned,
                        template = param.returnType,
                        actualInput = actualInput,
                        initialPolarity = Variance.IN_VARIANCE,
                    ).prepend(listOf(index)),
                )
            }
        }
        val paramTemplates = callableParamTemplates(
            call = call,
            refType = refType,
            paramStart = paramStart,
            returnSlot = returnSlot,
        )
        paramTemplates.forEachIndexed { index, template ->
            add(
                projectSlotCovered(
                    input = input,
                    aligned = aligned,
                    upperAligned = upperAligned,
                    template = template,
                    actualInput = actualInput,
                    initialPolarity = Variance.IN_VARIANCE,
                ).prepend(listOf(paramStart + index)),
            )
        }
        add(
            projectSlotCovered(
                input = input,
                aligned = aligned,
                upperAligned = upperAligned,
                template = call.symbol.returnType,
                actualInput = actualInput,
                initialPolarity = Variance.OUT_VARIANCE,
            ).prepend(listOf(returnSlot)),
        )
    }

    @Suppress("LongParameterList")
    private fun projectSlotCovered(
        input: KaType,
        aligned: CoveredPositions,
        upperAligned: CoveredPositions,
        template: KaType,
        actualInput: KaType?,
        initialPolarity: Variance,
    ): CoveredPositions {
        val base = sites.types.projectCovered(
            input = input,
            covered = aligned,
            template = template,
            actualInput = actualInput,
            initialPolarity = initialPolarity,
        )
        return if (upperAligned.isEmpty) {
            base
        } else {
            val upper = sites.types.projectCovered(
                input = input,
                covered = upperAligned,
                template = template,
                actualInput = actualInput,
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
        return sites.withSiblingStars(expanded, covered)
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
