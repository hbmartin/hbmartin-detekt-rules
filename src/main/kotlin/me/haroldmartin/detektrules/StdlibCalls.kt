package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.containingPackage
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.typeUtil.supertypes

// The function a call resolves to, including calls on implicit receivers, e.g. `with(list) { first() }`.
internal fun KtCallExpression.resolvedDescriptor(bindingContext: BindingContext): CallableDescriptor? =
    getResolvedCall(bindingContext)?.resultingDescriptor

// Whether the call is on the implicit extension or dispatch receiver of the given function, e.g. a lambda's.
internal fun KtExpression.hasImplicitReceiverOf(function: FunctionDescriptor, bindingContext: BindingContext): Boolean =
    getResolvedCall(bindingContext)?.run {
        (extensionReceiver as? ImplicitReceiver)?.declarationDescriptor == function ||
            (dispatchReceiver as? ImplicitReceiver)?.declarationDescriptor == function
    } == true

// The function a bound (`list::first`) or unbound (`List<Int>::first`) callable reference resolves to.
internal fun KtCallableReferenceExpression.resolvedDescriptor(bindingContext: BindingContext): CallableDescriptor? =
    callableReference.getResolvedCall(bindingContext)?.resultingDescriptor

// The enclosing expression for the same call, through wrappers and package qualifiers.
internal fun KtExpression.outerValueWrapper(): KtExpression? = when (val enclosing = parent) {
    is KtQualifiedExpression -> enclosing.takeIf { it.selectorExpression == this }
    is KtParenthesizedExpression -> enclosing
    is KtLabeledExpression -> enclosing
    is KtAnnotatedExpression -> enclosing
    else -> null
}

// The operands of `a to b`, `a.to(b)`, or the `Pair` constructor, in the order of the components they supply.
internal fun KtExpression.pairOperands(bindingContext: BindingContext): List<KtExpression?>? {
    val expression = KtPsiUtil.deparenthesize(this)
    val selector = (expression as? KtQualifiedExpression)?.selectorExpression as? KtCallExpression
    val call = (selector ?: expression)?.getResolvedCall(bindingContext)
    val name = call?.run { resultingDescriptor.original.fqNameSafe.asString() }
    return when {
        name == "kotlin.Pair.<init>" -> {
            call.valueArgumentsByIndex?.map { it.arguments.singleOrNull()?.getArgumentExpression() }
        }
        name != "kotlin.to" -> {
            null
        }
        expression is KtBinaryExpression -> {
            listOf(expression.left, expression.right)
        }
        expression is KtQualifiedExpression -> {
            listOf(expression.receiverExpression, selector?.valueArguments?.singleOrNull()?.getArgumentExpression())
        }
        else -> {
            null
        }
    }
}

internal fun KtExpression.valueCall(): KtCallExpression? = when (val expression = KtPsiUtil.deparenthesize(this)) {
    is KtCallExpression -> expression
    is KtQualifiedExpression -> expression.selectorExpression as? KtCallExpression
    else -> null
}

// The declared (substituted) receiver of the resolved function. Using the declaration rather than the
// receiver value handles explicit, implicit, safe-call, smart-cast, and callable reference receivers alike.
internal val CallableDescriptor.declaredReceiverType: KotlinType?
    get() = (extensionReceiverParameter ?: dispatchReceiverParameter)?.type

// Matches a function or property by its own FqName or that of any declaration it overrides, e.g. the
// `MutableList.iterator()` fake override matches `kotlin.collections.MutableIterable.iterator`.
internal fun CallableDescriptor.matchesOrOverrides(fqNames: Set<String>): Boolean {
    val declarations = (this as? CallableMemberDescriptor)?.overriddenTreeAsSequence(true) ?: sequenceOf(this)
    return declarations.any { it.fqNameSafe.asString() in fqNames }
}

// Uses the containing package rather than the FqName parent so members, e.g. `ArrayDeque.first()`, match too.
internal fun CallableDescriptor.isInPackage(packages: Set<String>): Boolean =
    containingPackage()?.asString() in packages

internal fun KotlinType.isOrExtendsAnyOf(fqNames: Set<String>): Boolean =
    fqNameString in fqNames || supertypes().any { it.fqNameString in fqNames }

internal val KotlinType.fqNameString: String?
    get() = constructor.declarationDescriptor?.run { fqNameSafe.asString() }

internal val KtCallExpression.argumentsHint: String
    get() = when {
        lambdaArguments.isNotEmpty() -> " { ... }"
        valueArguments.isEmpty() -> "()"
        else -> "(...)"
    }

internal val ELEMENT_CONTAINER_FACTORIES = setOf(
    "kotlin.arrayOf",
    "kotlin.collections.arrayListOf",
    "kotlin.collections.hashSetOf",
    "kotlin.collections.linkedSetOf",
    "kotlin.collections.listOf",
    "kotlin.collections.listOfNotNull",
    "kotlin.collections.mutableListOf",
    "kotlin.collections.setOf",
    "kotlin.collections.mutableSetOf",
    "kotlin.sequences.sequenceOf",
)

internal val TUPLE_CONSTRUCTORS = setOf("kotlin.Pair.<init>", "kotlin.Triple.<init>")
internal val MAP_FACTORIES = setOf(
    "kotlin.collections.hashMapOf",
    "kotlin.collections.linkedMapOf",
    "kotlin.collections.mapOf",
    "kotlin.collections.mutableMapOf",
)

// The property this class declares or inherits under the name, unwrapped to the declaration that implements it.
internal fun ClassDescriptor.memberProperty(name: Name): PropertyDescriptor? =
    unsubstitutedMemberScope.getContributedVariables(name, NoLookupLocation.FROM_IDE).singleOrNull()
        ?.let(DescriptorUtils::unwrapFakeOverride)
