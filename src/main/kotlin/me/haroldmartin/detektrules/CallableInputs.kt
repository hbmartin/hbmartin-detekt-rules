package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.types.Variance

internal data class CallableInputs(val context: List<KaType>, val receiver: List<KaType>, val parameters: List<KaType>)

internal fun KaSession.inputTypes(declaration: KtNamedDeclaration): CallableInputs {
    val symbol = declaration.symbol as? KaCallableSymbol
    return CallableInputs(
        context = symbol?.contextParameters.orEmpty().map { it.returnType },
        receiver = listOfNotNull(symbol?.receiverParameter?.returnType),
        parameters = (symbol as? KaFunctionSymbol)?.valueParameters.orEmpty().map { it.returnType },
    )
}

// Keep the different kinds of input separate. Related type parameters are rendered by name across the two modules.
internal fun KaSession.inputsMatch(first: CallableInputs, second: CallableInputs): Boolean =
    matchingTypes(first = first.context, second = second.context) &&
        matchingTypes(first = first.receiver, second = second.receiver) &&
        matchingTypes(first = first.parameters, second = second.parameters)

private fun KaSession.matchingTypes(first: List<KaType>, second: List<KaType>): Boolean = first.size == second.size &&
    first.zip(second).all { (left, right) -> sameInputType(left = left, right = right, depth = 0) }

@OptIn(KaExperimentalApi::class)
private fun KaSession.sameInputType(left: KaType, right: KaType, depth: Int): Boolean {
    val first = left.fullyExpandedType
    val second = right.fullyExpandedType
    val renderer = KaTypeRendererForSource.WITH_QUALIFIED_NAMES
    return when {
        first.render(renderer, Variance.INVARIANT) == second.render(renderer, Variance.INVARIANT) -> true
        depth >= MAX_INPUT_DEPTH || first !is KaClassType || second !is KaClassType -> false
        else -> sameClassInput(first, second, depth)
    }
}

private fun KaSession.sameClassInput(first: KaClassType, second: KaClassType, depth: Int): Boolean {
    val next = depth + 1
    if (first.isMarkedNullable != second.isMarkedNullable) return false
    return when {
        first is KaFunctionType && second is KaFunctionType -> {
            matchingFunctionInput(first, second, next)
        }

        first.classId == second.classId -> {
            val left = first.allTypeArguments
            val right = second.allTypeArguments
            left.size == right.size && left.zip(right).all { (a, b) ->
                sameProjection(first = a, second = b, depth = next)
            }
        }

        else -> {
            backingTypes(first).any { sameInputType(left = it, right = second, depth = next) } ||
                backingTypes(second).any { sameInputType(left = first, right = it, depth = next) }
        }
    }
}

private fun KaSession.sameProjection(first: KaTypeProjection, second: KaTypeProjection, depth: Int): Boolean =
    if (first is KaTypeArgumentWithVariance && second is KaTypeArgumentWithVariance) {
        first.variance == second.variance && sameInputType(left = first.type, right = second.type, depth = depth)
    } else {
        first.type == null && second.type == null
    }

private fun KaSession.matchingFunctionInput(first: KaFunctionType, second: KaFunctionType, depth: Int): Boolean {
    val left = first.contextParameterTypes + listOfNotNull(first.receiverType) + first.parameterTypes + first.returnType
    val right = second.contextParameterTypes + listOfNotNull(second.receiverType) +
        second.parameterTypes + second.returnType
    val hasFirstReceiver = first.receiverType != null
    val hasSecondReceiver = second.receiverType != null
    return first.classId == second.classId && first.contextParameterTypes.size == second.contextParameterTypes.size &&
        hasFirstReceiver == hasSecondReceiver && left.size == right.size &&
        left.zip(right).all { (a, b) -> sameInputType(left = a, right = b, depth = depth) }
}

private fun KaSession.backingTypes(type: KaClassType): Sequence<KaType> = actualsOf(type.symbol)
    .filter { actual ->
        val isBackingClass = actual is KaClassSymbol && !actual.isActual && actual.classId != type.classId
        actual is KaTypeAliasSymbol || isBackingClass
    }
    .mapNotNull { backingInputType(type, it) }

// Use the alias target symbol directly: the alias and expect class have the same class ID in Detekt's module.
@OptIn(KaExperimentalApi::class)
private fun KaSession.backingInputType(type: KaClassType, backing: KaClassLikeSymbol): KaType? {
    val alias = backing as? KaTypeAliasSymbol
    val expanded = alias?.run { expandedType.fullyExpandedType as? KaClassType }
    val target = expanded?.symbol ?: backing.takeIf { alias == null } ?: return null
    val projections = alias?.run { typeParameters.zip(type.typeArguments).toMap() }.orEmpty()
    val arguments = expanded?.run {
        allTypeArguments.map { projection ->
            val parameter = (projection.type as? KaTypeParameterType)?.symbol
            projections[parameter] ?: projection
        }
    } ?: type.allTypeArguments
    return typeCreator.classType(target) {
        isMarkedNullable = type.isMarkedNullable
        typeArguments { arguments }
    }
}

private const val MAX_INPUT_DEPTH = 16
