package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.getReturnTypeFromFunctionType
import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.types.typeUtil.isSubtypeOf

internal data class FactoryResult(val results: List<KtExpression>, val supplier: KtFunction? = null)

internal fun ResolvedCall<*>.callbackFactoryResult(bindingContext: BindingContext): FactoryResult? {
    val source = calledFunction()?.takeIf { it.containingFile == call.callElement.containingFile }
    val returned = source?.run { resultExpressions(bindingContext).singleOrNull() }
    val value = KtPsiUtil.deparenthesize(returned)
    val supplier = value?.valueCall()?.getResolvedCall(bindingContext)?.functionValue()
    val argument = (supplier ?: value)?.let { boundArgument(it, bindingContext) }
    val closure = value?.callbackFunction(bindingContext)
    return when {
        argument != null && supplier == null -> {
            FactoryResult(listOf(argument))
        }
        argument != null -> {
            argument.stableOrigin(bindingContext).callbackFunction(bindingContext)?.supplierResult(bindingContext)
        }
        closure != null -> {
            val captures = capturedArguments(closure, checkNotNull(source), bindingContext)
            FactoryResult((listOfNotNull(value) + captures).distinct())
        }
        else -> {
            null
        }
    }
}

// Follow values and helper bodies reachable from the returned closure. Observing a parameter while building
// the closure does not give the closure access to that parameter.
@Suppress("AvoidMutableCollections")
private fun ResolvedCall<*>.capturedArguments(
    closure: KtFunction,
    factory: KtNamedFunction,
    context: BindingContext,
): Set<KtExpression> = buildSet {
    val uses = ReceiverValueUses(context)
    val pending = ArrayDeque(listOfNotNull(closure.bodyExpression))
    val visited = mutableSetOf<KtExpression>()
    while (pending.isNotEmpty() && visited.size < MAX_FACTORY_ORIGINS) {
        val body = pending.removeLast()
        if (!visited.add(body)) continue
        for (reference in body.captureReferences(context, uses)) {
            boundArgument(reference, context)?.let(::add)
                ?: reference.stableLocalInitializer(context)?.takeIf { factory.isAncestor(it, strict = true) }?.run {
                    pending.addAll(resultOrigins(context).filter { it.getType(context).canCarryCallback() })
                }
        }
        pending.addAll(body.factoryHelperBodies(factory, context, uses))
    }
    if (pending.isNotEmpty()) {
        resultingDescriptor.valueParameters.filter { it.type.canCarryCallback() }
            .mapNotNullTo(this) { argumentAt(it.index) }
    }
}

private fun KtExpression.captureReferences(context: BindingContext, uses: ReceiverValueUses) =
    (sequenceOfNotNull(this as? KtNameReferenceExpression) + collectDescendantsOfType<KtNameReferenceExpression>())
        .filter { it.getType(context).canCarryCallback() && !uses.isInDormantFunction(it, this) }

private fun KtExpression.factoryHelperBodies(
    factory: KtNamedFunction,
    context: BindingContext,
    uses: ReceiverValueUses,
) = (sequenceOfNotNull(this as? KtCallExpression) + collectDescendantsOfType<KtCallExpression>())
    .filterNot { uses.isInDormantFunction(it, this) }
    .mapNotNull { it.getResolvedCall(context)?.calledFunction() }
    .filter { it.isLocal && factory.isAncestor(it, strict = true) }
    .mapNotNull { it.bodyExpression }

private fun ResolvedCall<*>.boundArgument(reference: KtExpression, bindingContext: BindingContext): KtExpression? {
    val parameter = (reference as? KtNameReferenceExpression)?.referencedVariable(bindingContext)
        as? ValueParameterDescriptor
    return parameter?.takeIf { it.containingDeclaration.original == resultingDescriptor.original }
        ?.let { argumentAt(it.index) }
}

// Known forwarding calls distinguish results from suppliers even when both are assignable to Any.
internal fun ResolvedCall<*>.argumentResults(bindingContext: BindingContext): List<FactoryResult> {
    val result = resultingDescriptor.returnType ?: return emptyList()
    val callSite = call.callElement as? KtCallExpression
    val suppliers = callSite?.valueArguments.orEmpty().filter { callSite?.returnsResultOf(it, bindingContext) == true }
    return if (suppliers.isNotEmpty()) {
        suppliers.mapNotNull { argument ->
            argument.getArgumentExpression()?.stableOrigin(bindingContext)?.callbackFunction(bindingContext)
                ?.supplierResult(bindingContext)
        }
    } else {
        val isOpaqueFactory = !callbackName.startsWith("kotlin.")
        // Stdlib packaging and search operations have their own origin rules. Opaque factories can capture
        // arguments inside a returned closure even when the signatures differ.
        callbackArguments(bindingContext).flatMap { argument ->
            val type = argument.getType(bindingContext)
            val produced = type?.takeIf { it.isBuiltinFunctionalType }?.getReturnTypeFromFunctionType()
            val function = argument.stableOrigin(bindingContext).callbackFunction(bindingContext)
            val supplier = function?.takeIf { produced?.isSubtypeOf(result) == true }?.supplierResult(bindingContext)
            val direct = FactoryResult(listOf(argument)).takeIf { isOpaqueFactory }
            listOfNotNull(direct, supplier)
        }
    }
}

private fun KtFunction.supplierResult(bindingContext: BindingContext): FactoryResult? =
    resultExpressions(bindingContext).takeIf { it.isNotEmpty() }?.let { FactoryResult(it, this) }

// An alias or branch has no body of its own. Bound the walk for cyclic or deeply nested source values.
@Suppress("AvoidMutableCollections")
internal fun KtExpression.resultOrigins(bindingContext: BindingContext): Sequence<KtExpression> = sequence {
    val pending = ArrayDeque(listOf(this@resultOrigins))
    val visited = mutableSetOf<KtExpression>()
    while (pending.isNotEmpty() && visited.size < MAX_FACTORY_ORIGINS) {
        val expression = pending.removeLast()
        val value = KtPsiUtil.deparenthesize(expression) ?: expression
        if (!visited.add(value)) continue
        val parts = value.factoryResultParts(bindingContext)
        if (parts.isEmpty()) yield(value) else pending.addAll(parts.asReversed())
    }
    if (pending.isNotEmpty()) yield(this@resultOrigins)
}

private fun KtExpression.factoryResultParts(bindingContext: BindingContext): List<KtExpression> =
    stableLocalInitializer(bindingContext)?.let(::listOf) ?: resultParts()

// A member's stored value carries its dispatch receiver, which the accessor scan must bind at the use.
internal fun KtExpression.stableLocalInitializer(bindingContext: BindingContext): KtExpression? {
    val reference = KtPsiUtil.deparenthesize(this) as? KtNameReferenceExpression
    val variable = reference?.referencedVariable(bindingContext)
    val property = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    return stableInitializer(bindingContext).takeIf { property?.isLocal == true }
}

private const val MAX_FACTORY_ORIGINS = 64
