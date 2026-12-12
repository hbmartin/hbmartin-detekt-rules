package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.PropertyAccessorDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.PropertySetterDescriptor
import org.jetbrains.kotlin.descriptors.VariableAccessorDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptorWithAccessors
import org.jetbrains.kotlin.diagnostics.DiagnosticWithParameters2
import org.jetbrains.kotlin.diagnostics.Errors
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.types.error.ErrorUtils
import org.jetbrains.kotlin.types.expressions.OperatorConventions
import org.jetbrains.kotlin.util.OperatorNameConventions

// A failed operator convention means that the operator is absent. A plain call that fails on its arguments still
// names the function it calls, so it does not require success.
internal data class ConventionCall(
    val names: List<Name>,
    val call: ResolvedCall<*>?,
    val isSuccessRequired: Boolean = true,
) {
    val resolved: ResolvedCall<*>?
        get() = call?.takeIf {
            (!isSuccessRequired || it.status.isSuccess) && !ErrorUtils.isError(it.resultingDescriptor)
        }

    constructor(name: Name, call: ResolvedCall<*>?) : this(listOf(name), call)
}

// Each entry is one operation. Alternative names in one entry describe a single operation such as +=.
internal fun KtElement.conventionCallsAt(context: BindingContext): List<ConventionCall>? = when (this) {
    is KtOperationReferenceExpression -> {
        listOf(ConventionCall(operationNames(), getResolvedCall(context))).takeUnless { comparesWithNull() }
            .orEmpty()
    }
    is KtCallExpression -> {
        val call = getResolvedCall(context)
        listOf(ConventionCall(listOf(OperatorNameConventions.INVOKE), call, isSuccessRequired = false))
    }
    is KtArrayAccessExpression -> {
        indexConventions(context)
    }
    is KtForExpression -> {
        loopConventions(context)
    }
    is KtDestructuringDeclarationEntry -> {
        listOfNotNull(componentConvention(context))
    }
    is KtProperty -> {
        listOfNotNull(providerConvention(context))
    }
    is KtNameReferenceExpression -> {
        localDelegateConventions(context)
    }
    else -> {
        null
    }
}

private fun KtForExpression.loopConventions(context: BindingContext): List<ConventionCall> {
    val range = loopRange ?: return emptyList()
    return listOf(
        ConventionCall(
            OperatorNameConventions.ITERATOR,
            context[BindingContext.LOOP_RANGE_ITERATOR_RESOLVED_CALL, range],
        ),
        ConventionCall(
            OperatorNameConventions.HAS_NEXT,
            context[BindingContext.LOOP_RANGE_HAS_NEXT_RESOLVED_CALL, range],
        ),
        ConventionCall(OperatorNameConventions.NEXT, context[BindingContext.LOOP_RANGE_NEXT_RESOLVED_CALL, range]),
    )
}

private fun KtDestructuringDeclarationEntry.componentConvention(context: BindingContext): ConventionCall? {
    val index = (parent as? KtDestructuringDeclaration)?.entries.orEmpty().indexOf(this)
    val call = context[BindingContext.COMPONENT_RESOLVED_CALL, this]
    return if (index < 0 || nameIdentifier?.text == "_") {
        null
    } else {
        ConventionCall(Name.identifier("component${index + 1}"), call)
    }
}

private fun KtArrayAccessExpression.indexConventions(context: BindingContext): List<ConventionCall> {
    val get = context[BindingContext.INDEXED_LVALUE_GET, this] ?: getResolvedCall(context)?.takeIf {
        it.resultingDescriptor.name == OperatorNameConventions.GET
    }
    val set = context[BindingContext.INDEXED_LVALUE_SET, this]
    return usedAccessors(
        ConventionCall(OperatorNameConventions.GET, get),
        ConventionCall(OperatorNameConventions.SET, set),
        context,
    )
}

private fun KtProperty.providerConvention(context: BindingContext): ConventionCall? {
    val descriptor = delegateDescriptor(context)
    // Incomplete code can declare a delegate with no expression after `by`.
    val expression = delegateExpression
    if (descriptor == null || expression == null) return null
    val call = context[BindingContext.PROVIDE_DELEGATE_RESOLVED_CALL, descriptor]
    // The absence of an optional operator is normal. A failed attempt can still have local candidates.
    val hasProviderError = context.diagnostics.forElement(expression).any { diagnostic ->
        diagnostic.factory == Errors.DELEGATE_PD_METHOD_NONE_APPLICABLE ||
            diagnostic.factory == Errors.DELEGATE_SPECIAL_FUNCTION_AMBIGUITY &&
            ((diagnostic as? DiagnosticWithParameters2<*, *, *>)?.a as? String)?.startsWith("provideDelegate(") == true
    }
    return if (call != null || hasProviderError) {
        ConventionCall(OperatorNameConventions.PROVIDE_DELEGATE, call)
    } else {
        null
    }
}

private fun KtNameReferenceExpression.localDelegateConventions(context: BindingContext): List<ConventionCall>? {
    val variable = (referencedVariable(context) as? VariableDescriptorWithAccessors)
        ?.takeUnless { it is PropertyDescriptor }
    val source = variable?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtProperty
    val isReference = (parent as? KtCallableReferenceExpression)?.callableReference == this
    if (variable == null || source?.hasDelegate() != true || isReference) return null
    val get = variable.getter?.convention(OperatorNameConventions.GET_VALUE, context)
    val set = variable.setter?.convention(OperatorNameConventions.SET_VALUE, context)
    return usedAccessors(get, set, context)
}

internal fun PropertyAccessorDescriptor.delegateConvention(context: BindingContext): ConventionCall? {
    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(correspondingProperty.original) as? KtProperty
    if (declaration?.hasDelegate() != true) return null
    val name = if (this is PropertySetterDescriptor) {
        OperatorNameConventions.SET_VALUE
    } else {
        OperatorNameConventions.GET_VALUE
    }
    return original.convention(name, context)
}

private fun VariableAccessorDescriptor.convention(name: Name, context: BindingContext): ConventionCall =
    ConventionCall(name, context[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, this])

// A comparison with `null` never calls `equals`, although K1 records the `equals` it would have used.
private fun KtOperationReferenceExpression.comparesWithNull(): Boolean {
    val comparison = (parent as? KtBinaryExpression)?.takeIf {
        operationSignTokenType in OperatorConventions.EQUALS_OPERATIONS
    }
    return listOfNotNull(comparison?.left, comparison?.right).any { operand ->
        KtPsiUtil.deparenthesize(operand)?.let(KtPsiUtil::isNullConstant) == true
    }
}

// Identity, short-circuit and equality operators never call a local operator: `equals` is always an override.
private fun KtOperationReferenceExpression.operationNames(): List<Name> {
    val isUnary = parent is KtUnaryExpression
    val token = operationSignTokenType
    val counterpart = token?.let { OperatorConventions.ASSIGNMENT_OPERATION_COUNTERPARTS[it] }
    return listOfNotNull(token, counterpart)
        .filterNot { it in OperatorConventions.NOT_OVERLOADABLE || it in OperatorConventions.EQUALS_OPERATIONS }
        .mapNotNull { OperatorConventions.getNameForOperationSymbol(it, isUnary, !isUnary) }
}
