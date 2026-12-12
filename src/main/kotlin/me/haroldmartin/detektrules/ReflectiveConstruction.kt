package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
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

    private enum class SiteFilter { POTENTIAL, REACHABLE }

    // An unknown instance can escape at any live use on the bounded frontier.
    data class ConstructionSite(val use: KtExpression?, val instance: KtExpression?)

    // Discover candidates for the reachability graph before evaluating their enclosing scopes.
    fun potentialSites(literal: KtExpression): Set<ConstructionSite> = constructionSites(literal, SiteFilter.POTENTIAL)

    // The expressions that hold an instance reflection constructs from this token. Null stands for a construction
    // whose instance is not visible here: a carrier escapes, an unknown call receives it, or the walk hits its bound.
    fun constructions(literal: KtExpression): Set<KtExpression?> =
        constructionSites(literal, SiteFilter.REACHABLE).map { it.instance }.toSet()

    @Suppress("AvoidMutableCollections")
    private fun constructionSites(literal: KtExpression, filter: SiteFilter): Set<ConstructionSite> = buildSet {
        val pending = ArrayDeque(listOf(literal))
        val visited = mutableSetOf<KtExpression>()
        val expanded = mutableSetOf<KtExpression>()
        while (pending.isNotEmpty()) {
            val carrier = pending.removeLast()
            val next = carrier.takeIf(visited::add)?.let { source ->
                uses.terminals(source)
                    .filter { it == null || filter == SiteFilter.POTENTIAL || !uses.isInDormantCode(it, literal) }
                    .map { it to useOf(it, filter) }
                    .toList()
            }.orEmpty()
            val carriers = next.flatMap { (_, use) -> (use as? Use.Carriers)?.expressions.orEmpty() }
                .filterNot(visited::contains)
            val instances = next.mapNotNull { (value, use) ->
                (use as? Use.Construction)?.let { ConstructionSite(value ?: carrier, it.instance) }
            }
            // Passive terminal reads do not spend entries in the carrier budget.
            if (carriers.isNotEmpty() || instances.isNotEmpty()) {
                expanded.add(carrier)
                addAll(instances)
                if (expanded.size > MAX_REFLECTION_CARRIERS) {
                    (sequenceOf(carrier) + carriers.asSequence() + pending.asSequence())
                        .filter { filter == SiteFilter.POTENTIAL || !uses.isInDormantCode(it, literal) }
                        .forEach { add(ConstructionSite(it, null)) }
                    break
                }
                pending.addAll(carriers)
            }
        }
    }

    private fun useOf(value: KtExpression?, filter: SiteFilter): Use = when (val parent = value?.parent) {
        is KtArrayAccessExpression -> {
            val get = context[BindingContext.INDEXED_LVALUE_GET, parent]
            val isElementGet = get?.run { resultingDescriptor.matchesOrOverrides(ELEMENT_GETS) } == true
            if (parent.arrayExpression == value && isElementGet) {
                Use.Carriers(listOf(parent))
            } else {
                otherUse(value, filter)
            }
        }
        is KtQualifiedExpression -> {
            if (parent.receiverExpression == value) selectorUse(parent) else otherUse(value, filter)
        }
        else -> {
            otherUse(value, filter)
        }
    }

    // A carrier's result carries the token on. A function argument of a carrier or an observation, such as the
    // predicate of `first` or `count`, sees each element, so reads of its parameters carry them on too.
    private fun selectorUse(access: KtQualifiedExpression): Use {
        val call = access.selectorExpression.getResolvedCall(context)
        val descriptor = call?.resultingDescriptor
        val target = (descriptor as? SyntheticJavaPropertyDescriptor)?.getMethod ?: descriptor
        val isCarrier = target?.matchesOrOverrides(REFLECTION_CARRIERS) == true
        val isObservation = !isCarrier && target?.matchesOrOverrides(REFLECTION_OBSERVATIONS) == true
        val reads = call?.takeIf { isCarrier || isObservation }?.elementReads()
        return when {
            target?.matchesOrOverrides(REFLECTION_INVOCATIONS) == true -> Use.Construction(access)
            reads == null -> Use.Construction(null)
            isCarrier -> Use.Carriers(listOf(access) + reads)
            else -> Use.Carriers(reads)
        }
    }

    // Reads of the parameters of each function literal this call receives. Null when a function argument is not a
    // literal, or destructures its parameter, so its use of the elements is not visible here.
    private fun ResolvedCall<*>.elementReads(): List<KtExpression>? {
        val functions = valueArguments.filterKeys { it.original.type.isBuiltinFunctionalType }.values
            .flatMap { it.arguments }
            .map { argument ->
                when (val value = KtPsiUtil.deparenthesize(argument.getArgumentExpression())) {
                    is KtLambdaExpression -> value.functionLiteral
                    is KtNamedFunction -> value.takeIf { it.name == null }
                    else -> null
                }
            }
        val isVisible = functions.all { function ->
            function != null && function.valueParameters.all { it.destructuringDeclaration == null }
        }
        return if (isVisible) functions.filterNotNull().flatMap(::parameterReads) else null
    }

    // An implicit `it` is among a literal's resolved value parameters.
    private fun parameterReads(function: KtFunction): List<KtExpression> {
        val parameters: Set<VariableDescriptor> =
            context[BindingContext.FUNCTION, function]?.valueParameters.orEmpty().map { it.original }.toSet()
        return function.bodyExpression?.collectDescendantsOfType<KtNameReferenceExpression> { reference ->
            reference.referencedVariable(context)?.original in parameters
        }.orEmpty()
    }

    private fun otherUse(value: KtExpression?, filter: SiteFilter): Use {
        val isUsed = when (filter) {
            SiteFilter.POTENTIAL -> value == null || !uses.observesOnly(value)
            SiteFilter.REACHABLE -> uses.mayUse(value)
        }
        return if (isUsed) Use.Construction(null) else Use.Passive
    }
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
    "java.lang.reflect.Member.getModifiers",
    "java.lang.reflect.Member.getName",
    "java.lang.reflect.Member.isSynthetic",
    "kotlin.Array.size",
    "kotlin.collections.Collection.isEmpty",
    "kotlin.collections.Collection.size",
    "kotlin.collections.count",
    "kotlin.collections.isEmpty",
    "kotlin.reflect.KAnnotatedElement.annotations",
    "kotlin.reflect.KCallable.name",
    "kotlin.reflect.KCallable.parameters",
    "kotlin.reflect.KCallable.visibility",
    "kotlin.reflect.KClass.qualifiedName",
    "kotlin.reflect.KClass.simpleName",
    "kotlin.reflect.jvm.isAccessible",
)
