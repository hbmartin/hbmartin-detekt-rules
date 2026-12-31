package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression

// Java parameter names may be synthesized from the class file. removeIf has exactly one argument.
internal fun KaSession.runsAtOnce(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol): Boolean {
    val index = callee.valueParameters.indexOf(parameter)
    val declarations = sequenceOf(callee) + callee.allOverriddenSymbols.filterIsInstance<KaFunctionSymbol>()
    return declarations.mapNotNull { it.fakeOverrideOriginal as? KaFunctionSymbol }.any { declared ->
        val name = declared.valueParameters.getOrNull(index)?.run { name.asString() }
        val isArrayInitializer = name == "init" && declared is KaConstructorSymbol &&
            declared.returnType.fqNameString in ARRAY_FQ_NAMES
        val isRemoveIf = index == 0 && declared.fqNameString in REMOVE_IF
        isArrayInitializer || isRemoveIf || name in EAGER_PARAMETERS[declared.fqNameString].orEmpty()
    }
}

// A comparator factory saves its selectors. They run within this calculation if the comparator is consumed here.
internal fun KaSession.comparatorRunsInCall(
    call: KtCallExpression,
    parameter: KaValueParameterSymbol,
    callee: KaFunctionSymbol,
): Boolean = isComparatorFactoryArgument(callee, parameter) && consumesComparator(call.outermostResult)

private tailrec fun KaSession.consumesComparator(comparator: KtExpression): Boolean {
    val member = (comparator.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == comparator }
    val selector = member?.selectorExpression as? KtCallExpression
    val function = selector?.let { resolvedFunctionCall(it) }?.symbol
    if (member != null && function?.fqNameString in COMPARATOR_RECEIVER_FACTORIES) {
        return consumesComparator(member.outermostResult)
    }
    val parentCall = comparator.argumentCall()
    val resolved = parentCall?.let { resolvedFunctionCall(it.first) }
    val parameter = resolved?.valueArgumentMapping?.get(parentCall.second.getArgumentExpression())?.symbol
    return when {
        resolved == null || parameter == null -> function?.fqNameString in COMPARE_METHODS
        isComparatorFactoryArgument(resolved.symbol, parameter) -> consumesComparator(parentCall.first.outermostResult)
        else -> runsAtOnce(resolved.symbol, parameter)
    }
}

private fun isComparatorFactoryArgument(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol): Boolean =
    callee.fqNameString in COMPARATOR_FACTORIES && parameter.name.asString() in COMPARATOR_PARAMETERS

private val REMOVE_IF = setOf("java.util.Collection.removeIf", "kotlin.collections.MutableCollection.removeIf")
private val COMPARE_METHODS = setOf("java.util.Comparator.compare", "kotlin.Comparator.compare")
private val COMPARATOR_PARAMETERS = setOf("selector", "selectors", "comparator", "comparison")
private val COMPARATOR_FACTORIES = setOf(
    "compareBy", "compareByDescending", "nullsFirst", "nullsLast", "then", "thenDescending",
    "thenBy", "thenByDescending", "thenComparator",
).map { "kotlin.comparisons.$it" }.toSet()
private val COMPARATOR_RECEIVER_FACTORIES = setOf(
    "kotlin.comparisons.then",
    "kotlin.comparisons.thenDescending",
    "kotlin.comparisons.thenBy",
    "kotlin.comparisons.thenByDescending",
    "kotlin.comparisons.thenComparator",
    "kotlin.comparisons.reversed",
    "java.util.Comparator.reversed",
)

// The callback positions that standard library functions consume before returning. Sequence.sortedWith is lazy.
private val EAGER_PARAMETERS = buildMap {
    val comparator = setOf("comparator")
    val predicate = setOf("predicate")
    val selector = setOf("selector")
    val transform = setOf("transform")
    put("kotlin.collections.removeAll", predicate)
    put("kotlin.collections.retainAll", predicate)
    put("kotlin.collections.sortWith", comparator)
    put("kotlin.collections.sortedWith", comparator)
    put("kotlin.collections.sortedArrayWith", comparator)
    put("kotlin.collections.isSortedWith", comparator)
    put("kotlin.sequences.isSortedWith", comparator)
    put("kotlin.comparisons.compareValuesBy", comparator + selector)
    put("kotlin.collections.binarySearch", comparator + "comparison")
    put("kotlin.collections.binarySearchBy", selector)
    put("kotlin.text.Regex.replace", transform)
    put("kotlin.text.replace", transform)
    for (name in listOf("sortBy", "sortByDescending", "sortedBy", "sortedByDescending")) {
        put("kotlin.collections.$name", selector)
    }
    for (packageName in listOf("kotlin.collections", "kotlin.sequences", "kotlin.text")) {
        put("$packageName.joinToString", transform)
        for (name in listOf("maxWith", "maxWithOrNull", "minWith", "minWithOrNull")) {
            put("$packageName.$name", comparator)
        }
        for (name in listOf("maxOfWith", "maxOfWithOrNull", "minOfWith", "minOfWithOrNull")) {
            put("$packageName.$name", comparator + selector)
        }
    }
}
