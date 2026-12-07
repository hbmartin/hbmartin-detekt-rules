@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.impl.SyntheticFieldDescriptor
import org.jetbrains.kotlin.load.java.descriptors.JavaPropertyDescriptor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue

// When the runtime class is unknown, every implementation it could be must read stored state. An enum's entries are all
// known, so each one's getter is a candidate. Otherwise the statically resolved declaration stands in for
// implementations that this file cannot see.
internal fun PropertyDescriptor.readsRetainedField(expression: KtExpression, context: BindingContext): Boolean {
    val exact = if (modality == Modality.FINAL) this else effectiveProperty(expression, context)
    val static = DescriptorUtils.unwrapFakeOverride(this)
    val enumClass = (containingDeclaration as? ClassDescriptor)?.takeIf { it.kind == ClassKind.ENUM_CLASS }
    val entries = enumClass?.run { unsubstitutedInnerClassesScope.getContributedDescriptors() }.orEmpty()
        .filterIsInstance<ClassDescriptor>()
        .filter { it.kind == ClassKind.ENUM_ENTRY }
    val possible = entries.map { it.memberProperty(name) ?: static }.ifEmpty { listOf(static) }
    val candidates = exact?.let(::listOf) ?: possible
    return candidates.all { it.mayReadStoredValue(context) }
}

private fun PropertyDescriptor.effectiveProperty(
    expression: KtExpression,
    context: BindingContext,
): PropertyDescriptor? {
    val read = if (expression is KtQualifiedExpression) expression.selectorExpression else expression
    val receiver = read.getResolvedCall(context)?.dispatchReceiver
    val staticClass = receiver?.run { type.constructor.declarationDescriptor } as? ClassDescriptor
    val exact = if (staticClass?.kind == ClassKind.ENUM_CLASS) {
        receiver.sourceExpression(context)?.enumEntry(context)
    } else {
        staticClass?.takeIf { it.modality == Modality.FINAL } ?: receiver?.exactClass(context)
    }
    return exact?.memberProperty(name)
}

private fun ReceiverValue.sourceExpression(context: BindingContext): KtExpression? = when (this) {
    is ExpressionReceiver -> expression
    is ImplicitReceiver -> declarationDescriptor.scopeReceiver(context)
    else -> null
}

private fun KtExpression.enumEntry(context: BindingContext): ClassDescriptor? {
    val origin = stableOrigin(context)
    val read = enumReference(origin)
    val property = read?.referencedVariable(context)
    val source = property?.let { field ->
        val owner = read.getResolvedCall(context)?.dispatchReceiver?.sourceExpression(context)
        owner?.constructorPropertySource(field, context)
    }
    val candidate = if (source == null) read else enumReference(source.stableOrigin(context))
    val entry = candidate?.let { context[BindingContext.REFERENCE_TARGET, it] } as? ClassDescriptor
    return entry?.takeIf { it.kind == ClassKind.ENUM_ENTRY }
}

private fun enumReference(expression: KtExpression): KtNameReferenceExpression? =
    when (val value = KtPsiUtil.deparenthesize(expression)) {
        is KtQualifiedExpression -> value.selectorExpression as? KtNameReferenceExpression
        is KtNameReferenceExpression -> value
        else -> null
    }

private fun ReceiverValue.exactClass(context: BindingContext): ClassDescriptor? = when (this) {
    is ExpressionReceiver -> expression.constructionClass(context)
    is ImplicitReceiver -> declarationDescriptor.scopeReceiver(context)?.constructionClass(context)
    else -> null
}

private fun KtExpression.constructionClass(context: BindingContext): ClassDescriptor? {
    val origin = stableOrigin(context)
    val actual = if (origin is KtThisExpression) {
        context[BindingContext.THIS_REFERENCE_TARGET, origin.instanceReference]
            ?.run { containingDeclaration.scopeReceiver(context) }
    } else {
        origin
    }
    val constructor = actual?.run { stableOrigin(context).valueCall() }?.resolvedDescriptor(context)
    return (constructor as? ClassConstructorDescriptor)?.constructedClass
}

internal fun DeclarationDescriptor.scopeReceiver(context: BindingContext): KtExpression? {
    val function = DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtFunctionLiteral
    val (call, _) = (function?.parent as? KtLambdaExpression)?.argumentCall() ?: return null
    val resolved = call.getResolvedCall(context)
    return when (resolved?.callbackName) {
        "kotlin.apply", "kotlin.run", "kotlin.runCatching" -> resolved.expressionReceiver
        "kotlin.with" -> resolved.arguments().firstOrNull()
        else -> null
    }
}

// An unknown getter (abstract, delegated, or a Java field) may return stored state. Only a visible getter that
// computes its result without reading the field is known to return a fresh value.
private fun PropertyDescriptor.mayReadStoredValue(context: BindingContext): Boolean {
    val property = original
    val hasField = property.backingField != null || context[BindingContext.BACKING_FIELD_REQUIRED, property] == true
    return when {
        extensionReceiverParameter != null -> false
        isDelegated -> !property.delegateReturnsFreshObject(context)
        modality == Modality.ABSTRACT || property is JavaPropertyDescriptor -> true
        else -> hasField && (getter?.isDefault == true || property.getterReturnsField(context))
    }
}

private fun PropertyDescriptor.delegateReturnsFreshObject(context: BindingContext): Boolean {
    val operator = getter?.let { context[BindingContext.DELEGATED_PROPERTY_RESOLVED_CALL, it] }?.resultingDescriptor
    val body = operator?.original?.takeIf { it.modality == Modality.FINAL }
        ?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtNamedFunction
    val results = body?.resultExpressions(context).orEmpty()
    return results.isNotEmpty() && results.all { result ->
        val call = KtPsiUtil.deparenthesize(result)?.valueCall().getResolvedCall(context)
        call?.resultingDescriptor is ClassConstructorDescriptor && result.hasFreshInputs(context)
    }
}

private fun KtExpression.hasFreshInputs(context: BindingContext): Boolean {
    val visit = DeepRecursiveFunction<KtExpression, Boolean> { input ->
        val expression = KtPsiUtil.deparenthesize(input) ?: input
        val call = expression.valueCall().getResolvedCall(context)
        when {
            context[BindingContext.COMPILE_TIME_VALUE, expression] != null -> {
                true
            }
            call?.callbackName in EMPTY_FACTORIES -> {
                true
            }
            call?.resultingDescriptor is ClassConstructorDescriptor -> {
                call.valueArguments.all { (parameter, argument) ->
                    if (argument.arguments.isEmpty() && parameter.declaresDefaultValue()) {
                        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(
                            parameter.original,
                        ) as? KtParameter
                        declaration?.defaultValue?.let { callRecursive(it) } == true
                    } else {
                        argument.arguments.all { value ->
                            value.getArgumentExpression()?.let { callRecursive(it) } == true
                        }
                    }
                }
            }
            else -> {
                false
            }
        }
    }
    return visit(this)
}

private val EMPTY_FACTORIES = setOf("emptyList", "emptySet", "emptyMap").map { "kotlin.collections.$it" }.toSet()

private fun PropertyDescriptor.getterReturnsField(context: BindingContext): Boolean {
    val body = (DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtProperty)?.getter
    val results = body?.resultExpressions(context).orEmpty()
    return results.isNotEmpty() && results.all { result ->
        val read = KtPsiUtil.deparenthesize(result) as? KtNameReferenceExpression
        val field = read?.referencedVariable(context) as? SyntheticFieldDescriptor
        field?.run { propertyDescriptor.original } == this
    }
}
