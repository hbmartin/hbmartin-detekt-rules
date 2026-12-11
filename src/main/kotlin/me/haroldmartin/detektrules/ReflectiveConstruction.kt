package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.synthetic.SyntheticJavaPropertyDescriptor

// A class token can be converted to a class, a collection of constructors, or a constructor handle. Only
// invocation or escape of a carrier may run construction. Metadata and accessibility operations are passive.
internal class ReflectiveConstruction(private val context: BindingContext, private val uses: ReceiverValueUses) {
    private sealed interface Use {
        data class Carrier(val expression: KtExpression) : Use
        data object Construction : Use
        data object Passive : Use
    }

    @Suppress("AvoidMutableCollections")
    fun mayConstruct(literal: KtExpression): Boolean {
        val pending = ArrayDeque(listOf(literal))
        val visited = mutableSetOf<KtExpression>()
        while (pending.isNotEmpty() && visited.size < MAX_REFLECTION_CARRIERS) {
            val carrier = pending.removeLast()
            if (!visited.add(carrier)) continue
            for (terminal in uses.terminals(carrier)) {
                when (val use = useOf(terminal)) {
                    is Use.Carrier -> pending.addLast(use.expression)
                    Use.Construction -> return true
                    Use.Passive -> Unit
                }
            }
        }
        return pending.any { it !in visited }
    }

    private fun useOf(value: KtExpression?): Use = when (val parent = value?.parent) {
        is KtArrayAccessExpression -> {
            val get = context[BindingContext.INDEXED_LVALUE_GET, parent]
            val isElementGet = get?.run { resultingDescriptor.matchesOrOverrides(ELEMENT_GETS) } == true
            if (parent.arrayExpression == value && isElementGet) Use.Carrier(parent) else otherUse(value)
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
            target?.matchesOrOverrides(REFLECTION_INVOCATIONS) == true -> Use.Construction
            target?.matchesOrOverrides(REFLECTION_CARRIERS) == true -> Use.Carrier(access)
            target?.matchesOrOverrides(REFLECTION_OBSERVATIONS) == true -> Use.Passive
            else -> Use.Construction
        }
    }

    private fun otherUse(value: KtExpression?): Use = if (uses.mayUse(value)) Use.Construction else Use.Passive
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
