@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.KaImplicitInvokeCall
import org.jetbrains.kotlin.analysis.api.resolution.KaSimpleCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaSubstitutor
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.buildSubstitutor
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.types.Variance

// Projects coverage from call arguments, SAM conversions, binary operators, array accesses, and property accesses into
// the expression's return type template.
internal class CollectionCallSites(private val sites: CollectionSignatureSites) {
    fun callPaths(call: KtCallExpression, skipIdentityArgs: Set<KtExpression> = emptySet()): CoveredPositions =
        with(sites.flow.session) {
            val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return CoveredPositions.EMPTY
            val template = resolved.symbol.returnType
            val parts = buildList {
                addAll(callTypeArgumentPaths(call, resolved, template))
                addAll(callValueArgumentPaths(resolved = resolved, template = template, skip = skipIdentityArgs))
                val receiverPart = callReceiverPaths(
                    call = call,
                    resolved = resolved,
                    template = template,
                    skip = skipIdentityArgs,
                )
                if (receiverPart != null) add(receiverPart)
            }
            CoveredPositions.merge(parts)
        }

    fun binaryPaths(binary: KtBinaryExpression): CoveredPositions = with(sites.flow.session) {
        val resolved = binary.resolveToCall()?.successfulFunctionCallOrNull() ?: return CoveredPositions.EMPTY
        val template = resolved.symbol.returnType
        val parts = buildList {
            val left = binary.left
            val leftInput = declaredReceiverType(resolved.symbol)
            val expectedLeft = expectedReceiverType(resolved)
            if (left != null && leftInput != null) {
                add(
                    projectedArgumentPaths(
                        argument = left,
                        input = leftInput,
                        expectedInput = expectedLeft,
                        template = template,
                    ),
                )
            }
            resolved.valueArgumentMapping.forEach { (argument, parameter) ->
                add(
                    projectedArgumentPaths(
                        argument = argument,
                        input = parameter.symbol.returnType,
                        expectedInput = parameter.returnType,
                        template = template,
                    ),
                )
            }
        }
        CoveredPositions.merge(parts)
    }

    fun arrayAccessPaths(access: KtArrayAccessExpression): CoveredPositions =
        with(sites.flow.session) { resolveArrayAccessPaths(access) }

    fun propertyAccessPaths(qualified: KtQualifiedExpression): CoveredPositions =
        with(sites.flow.session) { resolvePropertyAccessPaths(qualified) }

    fun alignCapturedUpperParts(
        parts: List<CollectionTypeAlignment.Part>,
        input: KaType,
        expectedInput: KaType?,
        isSpread: Boolean = false,
    ): CoveredPositions {
        val isBareCaptured = !isSpread &&
            sites.types.expand(input.unwrap()) is KaTypeParameterType &&
            expectedInput?.isCapturedContravariant() == true
        val capturedParts = if (isBareCaptured) {
            parts.filter { !it.covered.isEmpty && it.source?.isCapturedContravariant() == true }
        } else {
            emptyList()
        }
        return if (capturedParts.isEmpty()) {
            CoveredPositions.EMPTY
        } else {
            sites.types.alignParts(parts = capturedParts, target = expectedInput, keepsTargetLower = false)
        }
    }

    private fun KaSession.callValueArgumentPaths(
        resolved: KaFunctionCall<*>,
        template: KaType,
        skip: Set<KtExpression>,
    ): List<CoveredPositions> = resolved.valueArgumentMapping.mapNotNull { (argument, parameter) ->
        val input = parameter.symbol.returnType
        if (argument in skip && isIdentityProjection(input, template)) {
            null
        } else {
            val isSpread = (argument.parent as? KtValueArgument)?.getSpreadElement() != null
            projectedArgumentPaths(
                argument = argument,
                input = input,
                expectedInput = parameter.returnType,
                template = template,
                isSpread = isSpread,
            )
        }
    }

    private fun KaSession.callReceiverPaths(
        call: KtCallExpression,
        resolved: KaFunctionCall<*>,
        template: KaType,
        skip: Set<KtExpression>,
    ): CoveredPositions? {
        val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
        val receiverInput = if (resolved is KaImplicitInvokeCall) null else receiverTemplateType(resolved)
        if (receiver == null || receiverInput == null) return null
        return if (receiver in skip && isIdentityProjection(receiverInput, template)) {
            null
        } else {
            projectedArgumentPaths(
                argument = receiver,
                input = receiverInput,
                expectedInput = expectedReceiverType(resolved),
                template = template,
            )
        }
    }

    private fun isIdentityProjection(input: KaType, template: KaType): Boolean {
        val inputParam = (sites.types.expand(input.unwrap()) as? KaTypeParameterType)?.symbol
        val templateParam = (sites.types.expand(template.unwrap()) as? KaTypeParameterType)?.symbol
        return inputParam != null && inputParam == templateParam
    }

    private fun callTypeArgumentPaths(
        call: KtCallExpression,
        resolved: KaFunctionCall<*>,
        template: KaType,
    ): List<CoveredPositions> = buildList {
        call.typeArguments.forEachIndexed { index, projection ->
            val variable = resolved.symbol.typeParameters.getOrNull(index)
            val written = if (variable != null) sites.writtenPaths(projection.typeReference) else CoveredPositions.EMPTY
            if (variable != null && !written.isEmpty) {
                sites.types.pathsToBounded(template, variable).paths.forEach { prefix -> add(written.prepend(prefix)) }
            }
        }
    }

    private fun KaSession.receiverTemplateType(resolved: KaFunctionCall<*>): KaType? {
        val symbol = resolved.symbol
        return if (symbol is KaConstructorSymbol && resolved.dispatchReceiver != null) {
            ((symbol.containingDeclaration as? KaClassSymbol)?.containingDeclaration as? KaClassSymbol)?.defaultType
        } else {
            declaredReceiverType(symbol)
        }
    }

    // Align the argument's coordinate space to the parameter's expected type (including SAM conversions
    // and subtype widening), then project through the first type parameter into the call's return template.
    @Suppress("LongParameterList")
    private fun KaSession.projectedArgumentPaths(
        argument: KtExpression,
        input: KaType,
        expectedInput: KaType?,
        template: KaType,
        isSpread: Boolean = false,
    ): CoveredPositions {
        if (!sites.containsSite(argument) || !sites.types.canProject(input, template)) return CoveredPositions.EMPTY
        val parts = sites.branchParts(argument)
        return if (parts.all { it.covered.isEmpty }) {
            CoveredPositions.EMPTY
        } else {
            val samExpected = (expectedInput?.unwrap() as? KaClassType)?.takeIf { it !is KaFunctionType }
            val isSam = !isSpread && samExpected != null && isSamConverted(argument, expectedInput)
            val aligned = if (isSam) {
                samLambdaPaths(samExpected, argument, sites.coveredPaths(argument))
            } else {
                alignArgumentCovered(parts = parts, input = input, expectedInput = expectedInput, isSpread = isSpread)
            }
            val base = sites.types.projectCovered(
                input = input,
                covered = aligned,
                template = template,
                actualInput = expectedInput,
            )
            val upper = if (isSam) {
                CoveredPositions.EMPTY
            } else {
                projectCapturedUpperParts(
                    parts = parts,
                    input = input,
                    expectedInput = expectedInput,
                    template = template,
                    isSpread = isSpread,
                )
            }
            CoveredPositions.merge(listOf(base, upper))
        }
    }

    // When a bare type-parameter slot `v: S` receives a value that is already typed as `Captured(in X)` (and therefore
    // already carries upper-bound coverage), preserve its upper-bound coordinates into covariant/top-level `S`
    // positions of `template` without letting concrete lower-bound arguments cover those positions.
    private fun projectCapturedUpperParts(
        parts: List<CollectionTypeAlignment.Part>,
        input: KaType,
        expectedInput: KaType?,
        template: KaType,
        isSpread: Boolean = false,
    ): CoveredPositions {
        val aligned = alignCapturedUpperParts(
            parts = parts,
            input = input,
            expectedInput = expectedInput,
            isSpread = isSpread,
        )
        return if (aligned.isEmpty) {
            CoveredPositions.EMPTY
        } else {
            sites.types.projectCovered(
                input = input,
                covered = aligned,
                template = template,
                actualInput = expectedInput,
                initialCoord = CollectionCapturedVariance.CapturedCoord.UPPER,
            )
        }
    }

    private fun alignArgumentCovered(
        parts: List<CollectionTypeAlignment.Part>,
        input: KaType,
        expectedInput: KaType?,
        isSpread: Boolean,
    ): CoveredPositions {
        val sources = if (isSpread) {
            parts.mapNotNull { part ->
                val elementType =
                    (part.source?.let { sites.types.expand(it.unwrap()) } as? KaClassType)?.argumentType(0)
                elementType?.let { CollectionTypeAlignment.Part(source = it, covered = part.covered.forChild(0)) }
            }
        } else {
            parts
        }
        // A dispatch receiver can be a subtype of the declared receiver. View it as the declared classifier, as
        // a substituted parameter type already is, so its paths reach the coordinates `input` projects from.
        val inputClass = sites.types.expand(input.unwrap()) as? KaClassType
        val expected = if (inputClass != null) {
            sites.types.supertypeView(expectedInput, inputClass.classId)
                ?: expectedInput.takeIf { it is KaFlexibleType }
        } else {
            expectedInput
        }
        return if (inputClass != null && expected == null) {
            CoveredPositions.EMPTY
        } else {
            sites.types.alignParts(sources, expected)
        }
    }

    private fun KaSession.isSamConverted(argument: KtExpression, expectedInput: KaType): Boolean {
        val isSamRef = argument.isCallableReferenceExpression &&
            argument.expressionType?.isSubtypeOf(expectedInput) != true
        return argument.isFunctionValueExpression || isSamRef
    }

    private fun KaSession.samLambdaPaths(
        samType: KaClassType,
        argument: KtExpression,
        raw: CoveredPositions,
    ): CoveredPositions {
        val samClass = samType.symbol as? KaClassSymbol
        val samMethod = samClass?.run {
            memberScope.callables
                .filterIsInstance<KaNamedFunctionSymbol>()
                .singleOrNull { it.modality == KaSymbolModality.ABSTRACT }
        }
        if (samClass == null || samMethod == null) return CoveredPositions.EMPTY
        val samSlots = samMethod.contextParameters.map { it.returnType } +
            listOfNotNull(samMethod.receiverParameter?.returnType) +
            samMethod.valueParameters.map { it.returnType } +
            samMethod.returnType
        val samTemplate = samClass.defaultType
        val substitutor = samSubstitutor(samType)
        val actualFn = sites.effectiveType(argument)?.unwrap() as? KaClassType
        val lastSlot = samSlots.lastIndex
        val parts = samSlots.mapIndexedNotNull { slotIndex, slotTemplate ->
            val slotRaw = raw.forChild(slotIndex)
            if (slotRaw.isEmpty) {
                null
            } else {
                projectSamSlot(
                    slotTemplate = slotTemplate,
                    expectedSlot = substitutor.substitute(slotTemplate),
                    actualSlot = actualFn?.argumentType(slotIndex),
                    slotRaw = slotRaw,
                    samTemplate = samTemplate,
                    samType = samType,
                    isReturnSlot = slotIndex == lastSlot,
                )
            }
        }
        return CoveredPositions.merge(parts)
    }

    @Suppress("LongParameterList")
    private fun projectSamSlot(
        slotTemplate: KaType,
        expectedSlot: KaType,
        actualSlot: KaType?,
        slotRaw: CoveredPositions,
        samTemplate: KaType,
        samType: KaClassType,
        isReturnSlot: Boolean,
    ): CoveredPositions {
        val readAt = { polarity: Variance ->
            val slotAligned = sites.types.alignCovered(
                source = actualSlot,
                target = expectedSlot,
                covered = slotRaw,
                polarity = polarity,
            )
            sites.types.projectCovered(
                input = slotTemplate,
                covered = slotAligned,
                template = samTemplate,
                actualInput = expectedSlot,
                initialInputPolarity = polarity,
            )
        }
        // The SAM type keeps the lower bound of a captured argument to an invariant parameter (`Handler<in X>`), but
        // `IN_VARIANCE` reads the upper bound of `(T) -> Unit` and collapses `Cell<T>`. Only positions below such an
        // argument are also read at `OUT_VARIANCE`, which would let a concrete `in X` cover an `out Y` elsewhere.
        val base = if (isReturnSlot) {
            readAt(Variance.OUT_VARIANCE)
        } else {
            val lower = readAt(Variance.OUT_VARIANCE).belowInvariantCaptures(samType)
            CoveredPositions.merge(listOf(readAt(Variance.IN_VARIANCE), lower))
        }
        val isBareCapturedReturn = isReturnSlot &&
            sites.types.expand(slotTemplate.unwrap()) is KaTypeParameterType &&
            expectedSlot.isCapturedContravariant()
        return if (isBareCapturedReturn) {
            val upperAligned = sites.types.alignCovered(
                source = actualSlot,
                target = expectedSlot,
                covered = slotRaw,
                keepsTargetLower = false,
            )
            val upper = sites.types.projectCovered(
                input = slotTemplate,
                covered = upperAligned,
                template = samTemplate,
                actualInput = expectedSlot,
                initialCoord = CollectionCapturedVariance.CapturedCoord.UPPER,
            )
            CoveredPositions.merge(listOf(base, upper))
        } else {
            base
        }
    }

    // Only the coverage below a captured argument to an invariant SAM parameter. A prefix that starts above one is
    // dropped rather than narrowed, so the worst case is a duplicate finding.
    private fun CoveredPositions.belowInvariantCaptures(samType: KaClassType): CoveredPositions = CoveredPositions(
        exact = exact.filter { path -> entersInvariantCapture(samType, path) }.toSet(),
        prefixes = prefixes.filter { prefix -> entersInvariantCapture(samType, prefix.path) },
    )

    private fun entersInvariantCapture(samType: KaClassType, path: List<Int>): Boolean {
        val parameter = path.firstOrNull()?.let { index -> sites.types.templateParameter(samType, index) }
        return parameter?.variance == Variance.INVARIANT && entersCapture(samType, path)
    }

    // True when `path` leads to or through a captured `in X` argument of `type`.
    private tailrec fun entersCapture(type: KaType?, path: List<Int>): Boolean {
        val container = type?.let { sites.types.expand(it.unwrap()) as? KaClassType }
        val arguments = container?.allTypeArguments.orEmpty()
        val projection = path.firstOrNull()?.let(arguments::getOrNull)
        return when {
            projection == null -> false
            projection.isCapturedContravariant() -> true
            else -> entersCapture(projection.type, path.drop(1))
        }
    }

    private fun KaSession.resolveArrayAccessPaths(access: KtArrayAccessExpression): CoveredPositions {
        val array = access.arrayExpression
        val resolved = access.resolveToCall()?.successfulFunctionCallOrNull()
        val input = resolved?.run { declaredReceiverType(symbol) }
        val expected = resolved?.let(::expectedReceiverType)
        return if (array == null || resolved == null || input == null) {
            CoveredPositions.EMPTY
        } else {
            projectedArgumentPaths(
                argument = array,
                input = input,
                expectedInput = expected,
                template = resolved.symbol.returnType,
            )
        }
    }

    private fun KaSession.resolvePropertyAccessPaths(qualified: KtQualifiedExpression): CoveredPositions {
        val selector = qualified.selectorExpression as? KtNameReferenceExpression
        val call = selector?.resolveToCall()?.successfulVariableAccessCall()
        val input = call?.run { declaredReceiverType(symbol) }
        val expected = call?.let(::expectedReceiverType)
        return if (call == null || input == null) {
            CoveredPositions.EMPTY
        } else {
            projectedArgumentPaths(
                argument = qualified.receiverExpression,
                input = input,
                expectedInput = expected,
                template = call.symbol.returnType,
            )
        }
    }
}

// For extension receivers, `signature.receiverType` supplies the substituted declared receiver type (including
// nested subtype widenings like `List<Sub<A, B>>` -> `List<Super<B>>`), while dispatch receivers fall back to
// the receiver value's type which `projectedArgumentPaths` views as the declaring class.
private fun expectedReceiverType(call: KaSimpleCall<*, *>): KaType? = if (call.extensionReceiver != null) {
    call.signature.receiverType ?: call.extensionReceiver?.type
} else {
    call.dispatchReceiver?.type
}

private fun KaSession.samSubstitutor(samType: KaClassType): KaSubstitutor {
    val views = listOf(samType) + samType.allSupertypes.filterIsInstance<KaClassType>()
    return buildSubstitutor {
        views.forEach { view ->
            val template = view.symbol.defaultType as? KaClassType
            if (template != null) {
                val actualQualifiers = view.qualifiers.associateBy { it.symbol }
                template.qualifiers.forEach { qualifier ->
                    val actuals = actualQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
                    qualifier.typeArguments.zip(actuals).forEach { (paramProjection, actualProjection) ->
                        val param = (paramProjection.type?.unwrap() as? KaTypeParameterType)?.symbol
                        val arg = actualProjection.type
                        if (param != null && arg != null) substitution(param, arg)
                    }
                }
            }
        }
    }
}

private val KtExpression.isFunctionValueExpression: Boolean
    get() = when (val expression = KtPsiUtil.deparenthesize(this)) {
        is KtLambdaExpression -> true
        is KtNamedFunction -> expression.name == null
        else -> false
    }

private val KtExpression.isCallableReferenceExpression: Boolean
    get() = KtPsiUtil.deparenthesize(this) is KtCallableReferenceExpression
