@file:OptIn(KaExperimentalApi::class)

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import java.util.IdentityHashMap
import java.util.TreeSet

private typealias Position = List<Int>

// Evidence belongs to this file visit. An empty path denotes the value itself.
// Only selected sites and accepted written bindings can displace a name finding.
@Suppress("AvoidMutableCollections")
internal class CollectionSignatureSites(
    private val flow: CollectionValueFlow,
    private val types: CollectionTypes,
    private val writtenType: (KtTypeReference) -> KaType?,
    private val exposedType: (KtExpression) -> KaFunctionType?,
) {
    private val sites = mutableSetOf<KtElement>()
    private val offsets = TreeSet<Int>()
    private val paths = IdentityHashMap<KtExpression, Set<Position>>()

    fun record(element: KtElement) {
        sites.add(element)
        offsets.add(element.textRange.startOffset)
    }

    fun remaining(value: KtExpression?, result: KaClassType): List<CollectionTypes.TypePosition> {
        val positions = types.mutableArguments(result)
        if (positions.isEmpty() || value == null) return positions
        val covered = coveredPaths(value)
        return positions.filterNot { it.indices in covered }
    }

    fun hasReturnSite(function: KtFunction): Boolean =
        flow.resultExpressions(function).any { emptyList<Int>() in coveredPaths(it) }

    // A large local body may have no findings at all. Avoid resolving its calls again.
    private fun containsSite(element: KtElement): Boolean {
        val range = element.textRange
        val first = offsets.ceiling(range.startOffset)
        return first != null && first < range.endOffset
    }

    private fun coveredPaths(value: KtExpression): Set<Position> = paths.getOrPut(value) {
        // The receiver of an extension call sits outside the selector's text range.
        val outer = (value as? KtCallExpression)?.getQualifiedExpressionForSelector() ?: value
        if (containsSite(outer)) collectPaths(value) else emptySet()
    }

    private fun collectPaths(value: KtExpression): Set<Position> = when {
        value is KtLambdaExpression -> callbackPaths(value.functionLiteral)

        value is KtNamedFunction && value.isFunctionValue -> callbackPaths(value)

        else -> buildSet {
            if (value in sites) add(emptyList())
            flow.valueParts(value).flatMapTo(this, ::coveredPaths)
            if (value is KtCallExpression) addAll(callPaths(value))
            if (value is KtBinaryExpression) addAll(pairPaths(value))
        }
    }

    private fun writtenPaths(reference: KtTypeReference?): List<Position> {
        if (reference == null || !containsSite(reference)) return emptyList()
        val type = writtenType(reference)
        val classifier = type as? KaClassType
        return buildList {
            if (reference in sites) {
                if (type != null && types.isMutableCollection(type)) add(emptyList())
                if (classifier != null) addAll(types.implicitMutablePaths(classifier))
            }
            val written = classifier?.abbreviation ?: classifier
            if (written != null) {
                reference.argumentTypeReferences().forEachIndexed { index, argument ->
                    val nested = writtenPaths(argument)
                    types.argumentPrefixes(written, index).forEach { prefix -> nested.mapTo(this) { prefix + it } }
                }
            }
        }
    }

    private fun callbackPaths(function: KtFunction): Set<Position> {
        val symbol = with(flow.session) { function.symbol } as? KaFunctionSymbol ?: return emptySet()
        val contexts = symbol.contextParameters.size
        val offset = contexts + if (symbol.receiverParameter == null) 0 else 1
        val exposed = exposedType(function.valueExpression)
        val output = exposed?.run { typeArguments.lastIndex } ?: offset + symbol.valueParameters.size
        return buildSet {
            fun slot(index: Int, reference: KtTypeReference?) {
                val written = writtenPaths(reference)
                val target = exposed?.argumentType(index)
                val source = reference?.let(writtenType)
                val positions = types.alignPositions(source, target, written)
                positions.mapTo(this) { listOf(index) + it }
            }

            function.contextParameters.forEachIndexed { index, parameter -> slot(index, parameter.typeReference) }
            slot(contexts, function.receiverTypeReference)
            function.valueParameters.forEachIndexed { index, parameter ->
                slot(offset + index, parameter.typeReference)
            }
            slot(output, function.typeReference)
            if (function.valueExpression in sites) add(listOf(output))
            flow.resultExpressions(function).forEach { expression ->
                coveredPaths(expression).mapTo(this) { listOf(output) + it }
            }
        }
    }

    private fun callPaths(call: KtCallExpression): List<Position> = with(flow.session) {
        val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return emptyList()
        val template = resolved.symbol.returnType
        buildList {
            call.typeArguments.forEachIndexed { index, projection ->
                val variable = resolved.symbol.typeParameters.getOrNull(index)
                if (variable != null) {
                    val written = writtenPaths(projection.typeReference)
                    template.pathsTo(variable).forEach { prefix -> written.mapTo(this) { prefix + it } }
                }
            }
            resolved.valueArgumentMapping.forEach { (argument, parameter) ->
                addAll(projectedPaths(argument, parameter.symbol.returnType, template))
            }
            val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
            val input = resolved.symbol.receiverParameter?.returnType
            if (receiver != null && input != null) addAll(projectedPaths(receiver, input, template))
            if (flow.returnedLambdaResults(call).isNotEmpty()) {
                val skipped = flow.nonLambdaResultOrigin(call) as? CollectionValueFlow.ValueOrigin.Expression
                if (skipped != null) addAll(coveredPaths(skipped.expression))
            }
        }
    }

    // Stop at the first type parameter, then preserve the remaining path inside its
    // substitution. For Pair<K,V> -> Map<K,V>, V can itself contain several positions.
    private fun projectedPaths(argument: KtExpression, input: KaType, template: KaType): List<Position> =
        coveredPaths(argument).flatMap { path ->
            project(input, path, template)
        }

    private fun pairPaths(pair: KtBinaryExpression): List<Position> {
        val name = with(flow.session) { resolvedCallableOf(pair)?.fqNameString }
        if (name != "kotlin.to") return emptyList()
        return listOfNotNull(pair.left, pair.right).flatMapIndexed { index, argument ->
            coveredPaths(argument).map { listOf(index) + it }
        }
    }
}

private tailrec fun project(input: KaType, path: Position, template: KaType): List<Position> {
    if (input is KaTypeParameterType) return template.pathsTo(input.symbol).map { it + path }
    val next = path.firstOrNull()?.let { (input as? KaClassType)?.argumentType(it) }
    return if (next == null) emptyList() else project(next, path.drop(1), template)
}
