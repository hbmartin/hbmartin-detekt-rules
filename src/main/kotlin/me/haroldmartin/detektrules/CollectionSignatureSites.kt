@file:OptIn(KaExperimentalApi::class)

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction

// A position can be accounted for by a more precise site on this declaration. Match positions
// through the callable's generic signature before substitution, so equal sibling types stay distinct.
internal class CollectionSignatureSites(
    private val flow: CollectionValueFlow,
    private val types: CollectionTypes,
    private val isLocalAllowed: Boolean,
) {
    fun remaining(value: KtExpression?, result: KaClassType): List<CollectionTypes.TypePosition> {
        val positions = types.mutableArguments(result)
        if (positions.isEmpty() || value == null) return positions
        val covered = coveredPaths(value, result).toSet()
        return positions.filterNot { it.indices in covered }
    }

    private fun coveredPaths(value: KtExpression, type: KaClassType): List<List<Int>> =
        flow.valueSources(value).flatMap { source ->
            when {
                type is KaFunctionType -> callbackPaths(source, type)
                isLocalAllowed -> emptyList()
                source is KtCallExpression -> argumentPaths(source, type)
                source is KtBinaryExpression -> pairPaths(source, type)
                else -> emptyList()
            }
        }.toList()

    private fun callbackPaths(source: KtExpression, type: KaFunctionType): List<List<Int>> {
        val function = when (source) {
            is KtLambdaExpression -> source.functionLiteral
            is KtNamedFunction -> source.takeIf { it.isFunctionValue }
            else -> null
        } ?: return emptyList()
        val output = type.typeArguments.lastIndex
        val slots = writtenSlots(function, type)
        val written = types.mutableArguments(type).mapNotNull { position ->
            position.indices.takeIf { it.firstOrNull() in slots }
        }
        val result = type.returnType
        val nested = (result as? KaClassType)?.let { returned ->
            flow.resultExpressions(function).flatMap { coveredPaths(it, returned) }
        }.orEmpty()
        val direct = if (types.isMutableCollection(result)) listOf(listOf(output)) else emptyList()
        return written + direct + nested.map { listOf(output) + it }
    }

    private fun writtenSlots(function: KtFunction, type: KaFunctionType): Set<Int> = buildSet {
        val offset = type.typeArguments.lastIndex - function.valueParameters.size
        function.contextParameters.indices.forEach { add(it) }
        if (function.receiverTypeReference != null) add(function.contextParameters.size)
        function.valueParameters.forEachIndexed { index, parameter ->
            if (parameter.typeReference != null) add(offset + index)
        }
        if (function.typeReference != null) add(type.typeArguments.lastIndex)
    }

    private fun argumentPaths(call: KtCallExpression, type: KaClassType): List<List<Int>> = with(flow.session) {
        val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return emptyList()
        val template = (resolved.symbol.returnType as? KaClassType)?.takeIf { it.classId == type.classId }
            ?: return emptyList()
        val explicit = call.typeArguments.flatMapIndexed { index, projection ->
            val variable = resolved.symbol.typeParameters.getOrNull(index)
            if (variable == null || projection.typeReference == null) emptyList() else template.pathsTo(variable)
        }
        val written = types.mutableArguments(type).mapNotNull { position ->
            position.indices.takeIf { path -> explicit.any { path.take(it.size) == it } }
        }
        written + resolved.valueArgumentMapping.flatMap { (argument, parameter) ->
            val input = parameter.symbol.returnType
            when (input) {
                is KaTypeParameterType -> template.pathsTo(input.symbol).flatMap { argumentSites(argument, type, it) }
                is KaClassType -> projectedPaths(argument, input, template)
                else -> emptyList()
            }
        }
    }

    // For mapOf(key to value) and lazy { value }, project each reported input position through
    // the type parameter at that position in the formal argument.
    private fun projectedPaths(argument: KtExpression, input: KaClassType, template: KaClassType): List<List<Int>> {
        val actual = with(flow.session) { argument.expressionType } as? KaClassType ?: return emptyList()
        return coveredPaths(argument, actual).flatMap { path ->
            val parameter = path.fold<Int, KaType?>(input) { current, index ->
                (current as? KaClassType)?.argumentType(index)
            } as? KaTypeParameterType
            if (parameter == null) emptyList() else template.pathsTo(parameter.symbol)
        }
    }

    private fun pairPaths(pair: KtBinaryExpression, type: KaClassType): List<List<Int>> {
        val name = with(flow.session) { resolvedCallableOf(pair)?.fqNameString }
        if (name != "kotlin.to" || type.classId.asSingleFqName().asString() != "kotlin.Pair") return emptyList()
        return listOfNotNull(pair.left, pair.right).flatMapIndexed { index, argument ->
            argumentSites(argument, type, listOf(index))
        }
    }

    private fun argumentSites(argument: KtExpression, type: KaClassType, path: List<Int>): List<List<Int>> {
        val slot = path.fold<Int, KaClassType?>(type) { current, index ->
            current?.argumentType(index) as? KaClassType
        } ?: return emptyList()
        val isProducer = types.isMutableCollection(slot) && argument.valueCall() != null
        val producer = if (isProducer) listOf(path) else emptyList()
        return producer + coveredPaths(argument, slot).map { path + it }
    }
}
