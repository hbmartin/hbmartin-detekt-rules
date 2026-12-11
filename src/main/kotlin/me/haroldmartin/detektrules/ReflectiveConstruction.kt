package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.synthetic.SyntheticJavaPropertyDescriptor
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

// A class token can be converted to a class, a collection of constructors, or a constructor handle. Only
// invocation or escape of a carrier may run construction. Metadata and accessibility operations are passive.
internal class ReflectiveConstruction(private val context: BindingContext, private val uses: ReceiverValueUses) {
    private sealed interface Use {
        data class Carriers(val expressions: List<KtExpression>) : Use
        data class Construction(val instance: KtExpression?) : Use
        data object Passive : Use
    }

    fun mayConstruct(literal: KtExpression): Boolean = constructions(literal).isNotEmpty()

    // The expressions that hold an instance reflection constructs from this token. Null stands for a construction
    // whose instance is not visible here: a carrier escapes, an unknown call receives it, or the walk hits its bound.
    @Suppress("AvoidMutableCollections")
    fun constructions(literal: KtExpression): Set<KtExpression?> = buildSet {
        val pending = ArrayDeque(listOf(literal))
        val visited = mutableSetOf<KtExpression>()
        while (pending.isNotEmpty() && visited.size < MAX_REFLECTION_CARRIERS) {
            val carrier = pending.removeLast()
            if (!visited.add(carrier)) continue
            val next = uses.terminals(carrier).map(::useOf).toList()
            next.filterIsInstance<Use.Carriers>().flatMapTo(pending) { it.expressions }
            next.filterIsInstance<Use.Construction>().mapTo(this) { it.instance }
        }
        if (pending.any { it !in visited }) add(null)
    }

    private fun useOf(value: KtExpression?): Use = when (val parent = value?.parent) {
        is KtArrayAccessExpression -> {
            val get = context[BindingContext.INDEXED_LVALUE_GET, parent]
            val isElementGet = get?.run { resultingDescriptor.matchesOrOverrides(ELEMENT_GETS) } == true
            if (parent.arrayExpression == value && isElementGet) Use.Carriers(listOf(parent)) else otherUse(value)
        }
        is KtQualifiedExpression -> {
            if (parent.receiverExpression == value) selectorUse(parent) else otherUse(value)
        }
        else -> {
            otherUse(value)
        }
    }

    private fun selectorUse(access: KtQualifiedExpression): Use {
        val descriptor = access.selectorExpression.getResolvedCall(context)?.resultingDescriptor
        val target = (descriptor as? SyntheticJavaPropertyDescriptor)?.getMethod ?: descriptor
        return when {
            target?.matchesOrOverrides(REFLECTION_INVOCATIONS) == true -> Use.Construction(access)
            target?.matchesOrOverrides(REFLECTION_CARRIERS) == true -> Use.Carriers(listOf(access))
            target?.matchesOrOverrides(REFLECTION_OBSERVATIONS) == true -> Use.Passive
            else -> Use.Construction(null)
        }
    }

    private fun otherUse(value: KtExpression?): Use = if (uses.mayUse(value)) Use.Construction(null) else Use.Passive
}

// The local class a class literal such as `Local::class` names.
internal fun KtClassLiteralExpression.localClass(context: BindingContext): KtClass? {
    val lhs = receiverExpression?.let { context[BindingContext.DOUBLE_COLON_LHS, it] }
    val descriptor = (lhs as? DoubleColonLHS.Type)?.run { type.constructor.declarationDescriptor } as? ClassDescriptor
    val declaration = descriptor?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtClass
    return declaration?.takeIf { it.isLocal }
}

private const val MAX_REFLECTION_CARRIERS = 64
private val ELEMENT_GETS = setOf("kotlin.Array.get", "kotlin.collections.List.get")
private val REFLECTION_INVOCATIONS = setOf(
    "java.lang.Class.newInstance",
    "java.lang.reflect.Constructor.newInstance",
    "kotlin.reflect.KCallable.call",
    "kotlin.reflect.KCallable.callBy",
    "kotlin.reflect.full.createInstance",
)
private val REFLECTION_CARRIERS = ELEMENT_GETS + setOf(
    "kotlin.jvm.java",
    "kotlin.jvm.javaObjectType",
    "kotlin.jvm.kotlin",
    "kotlin.reflect.KClass.constructors",
    "kotlin.reflect.full.primaryConstructor",
    "kotlin.reflect.jvm.javaConstructor",
    "kotlin.reflect.jvm.kotlinFunction",
    "java.lang.Class.getConstructor",
    "java.lang.Class.getConstructors",
    "java.lang.Class.getDeclaredConstructor",
    "java.lang.Class.getDeclaredConstructors",
    "kotlin.collections.elementAt",
    "kotlin.collections.elementAtOrNull",
    "kotlin.collections.first",
    "kotlin.collections.firstOrNull",
    "kotlin.collections.last",
    "kotlin.collections.lastOrNull",
    "kotlin.collections.single",
    "kotlin.collections.singleOrNull",
)
private val REFLECTION_OBSERVATIONS = setOf(
    "java.lang.Class.getName",
    "java.lang.Class.getSimpleName",
    "java.lang.reflect.AccessibleObject.isAccessible",
    "java.lang.reflect.AccessibleObject.setAccessible",
    "java.lang.reflect.AccessibleObject.trySetAccessible",
    "java.lang.reflect.Executable.getParameterCount",
    "java.lang.reflect.Member.getName",
    "kotlin.Array.size",
    "kotlin.collections.Collection.isEmpty",
    "kotlin.collections.Collection.size",
    "kotlin.collections.count",
    "kotlin.collections.isEmpty",
    "kotlin.reflect.KCallable.name",
    "kotlin.reflect.KCallable.parameters",
    "kotlin.reflect.KClass.qualifiedName",
    "kotlin.reflect.KClass.simpleName",
    "kotlin.reflect.jvm.isAccessible",
)
