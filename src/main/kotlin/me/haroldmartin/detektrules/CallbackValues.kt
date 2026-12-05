package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PackageFragmentDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.descriptors.impl.SyntheticFieldDescriptor
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ClassQualifier
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.KotlinType

internal sealed interface CallbackValue
internal data class ExpressionValue(val expression: KtExpression) : CallbackValue
internal data class Receiver(val declaration: DeclarationDescriptor) : CallbackValue
internal data class Slot(val declaration: DeclarationDescriptor, val owner: CallbackValue? = null) : CallbackValue
internal data class LocalVersion(val definition: KtExpression) : CallbackValue
internal data class Contents(val value: CallbackValue) : CallbackValue
internal data class StoredIn(val owner: CallbackValue, val type: KotlinType?) : CallbackValue
internal typealias Transfer = Pair<CallbackValue, CallbackValue>

internal class CallbackValues(private val flow: MutableValueFlow) {
    private val bindingContext = flow.bindingContext

    fun node(expression: KtExpression): CallbackValue =
        identities(expression).singleOrNull() ?: ExpressionValue(expression)

    fun identities(expression: KtExpression): List<CallbackValue> {
        val value = KtPsiUtil.deparenthesize(expression) ?: expression
        return when (value) {
            is KtBinaryExpressionWithTypeRHS -> {
                identities(value.left)
            }
            is KtThisExpression -> {
                listOfNotNull(
                    bindingContext[BindingContext.THIS_REFERENCE_TARGET, value.instanceReference]
                        ?.run { Receiver(containingDeclaration.original) },
                )
            }
            is KtNameReferenceExpression -> {
                value.slots()
            }
            is KtQualifiedExpression -> {
                (value.selectorExpression as? KtNameReferenceExpression)?.slots().orEmpty()
            }
            else -> {
                emptyList()
            }
        }.ifEmpty { listOf(ExpressionValue(value)) }
    }

    fun retainedFieldSlots(expression: KtExpression): List<Slot> =
        identities(expression).filterIsInstance<Slot>().filter { slot ->
            slot.owner != null && (slot.declaration as? PropertyDescriptor)?.readsBackingField(bindingContext) == true
        }

    fun receiver(value: ReceiverValue?): List<CallbackValue> = when (value) {
        is ExpressionReceiver -> receiverIdentities(value.expression)
        is ImplicitReceiver -> listOf(Receiver(value.declarationDescriptor.original))
        else -> emptyList()
    }

    fun definition(expression: KtExpression, variable: VariableDescriptor): CallbackValue =
        if (variable.isVar) LocalVersion(expression) else Slot(variable.original)

    // A stable member alias uses the same owner. The initializer of a fresh field belongs to each instance.
    private fun KtNameReferenceExpression.slots(): List<CallbackValue> {
        val variable = referencedVariable(bindingContext) ?: return listOfNotNull(namedReceiver())
        val owners = getQualifiedExpressionForSelector()?.let { receiverIdentities(it.receiverExpression) }
            ?: readReceiver()
        val property = variable as? PropertyDescriptor
        return when {
            owners.isNotEmpty() && property?.isStableField == true -> {
                owners.map { Slot(property.fieldOrigin(bindingContext), it) }
            }
            owners.isNotEmpty() -> {
                owners.map { Slot(variable.original, it) }
            }
            variable.isVar && property == null -> {
                flow.callbackReferences(containingKtFile).definitions(this, variable).map(::LocalVersion)
            }
            // A top-level val that aliases another names the same object.
            property?.isStableField == true && property.containingDeclaration is PackageFragmentDescriptor -> {
                listOf(Slot(property.fieldOrigin(bindingContext)))
            }
            else -> {
                listOf(Slot(variable.original))
            }
        }
    }

    private fun receiverIdentities(expression: KtExpression): List<CallbackValue> =
        identities(expression).map { value ->
            if ((value as? Slot)?.hasUnstableProperty == true) ExpressionValue(expression) else value
        }

    private fun KtNameReferenceExpression.readReceiver(): List<CallbackValue> {
        // For a variable invoked as a function, the invoke receiver can be this very callee.
        val call = getResolvedCall(bindingContext)?.let { (it as? VariableAsFunctionResolvedCall)?.variableCall ?: it }
        return receiver(call?.extensionReceiver ?: call?.dispatchReceiver)
    }

    private fun KtNameReferenceExpression.namedReceiver(): Receiver? {
        val qualifier = bindingContext[BindingContext.QUALIFIER, this] as? ClassQualifier
        val type = qualifier?.classValueReceiver?.type ?: return null
        return type.constructor.declarationDescriptor?.run { Receiver(original) }
    }
}

private val PropertyDescriptor.isStableField: Boolean
    get() = !isVar && modality == Modality.FINAL && getter?.isDefault == true && extensionReceiverParameter == null

internal val Slot.hasUnstableProperty: Boolean
    get() = (declaration as? PropertyDescriptor)?.isStableField == false

private fun PropertyDescriptor.readsBackingField(context: BindingContext): Boolean {
    if (modality != Modality.FINAL || extensionReceiverParameter != null || isDelegated) return false
    val property = original
    val hasField = property.backingField != null || context[BindingContext.BACKING_FIELD_REQUIRED, property] == true
    return hasField && (getter?.isDefault == true || property.getterReturnsField(context))
}

private fun PropertyDescriptor.getterReturnsField(context: BindingContext): Boolean {
    val body = (DescriptorToSourceUtils.descriptorToDeclaration(this) as? KtProperty)?.getter
    val results = body?.resultExpressions(context).orEmpty()
    return results.isNotEmpty() && results.all { result ->
        val read = KtPsiUtil.deparenthesize(result) as? KtNameReferenceExpression
        val field = read?.referencedVariable(context) as? SyntheticFieldDescriptor
        field?.run { propertyDescriptor.original } == this
    }
}

private fun PropertyDescriptor.fieldOrigin(bindingContext: BindingContext): PropertyDescriptor =
    generateSequence(this) { field ->
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(field) as? KtProperty
        val initializer = KtPsiUtil.deparenthesize(declaration?.initializer)
        val read = when (initializer) {
            is KtNameReferenceExpression -> {
                initializer
            }
            is KtQualifiedExpression -> {
                (initializer.selectorExpression as? KtNameReferenceExpression)
                    ?.takeIf { initializer.receiverExpression is KtThisExpression }
            }
            else -> {
                null
            }
        }
        read?.referencedVariable(bindingContext)?.let { it as? PropertyDescriptor }?.takeIf {
            it.isStableField && it.containingDeclaration.original == field.containingDeclaration.original
        }
    }.take(MAX_ALIAS_STEPS + 1).lastOrNull()?.original ?: original

internal val CallbackValue.hasStableIdentity: Boolean
    get() = when (this) {
        is Slot -> {
            (declaration as? PropertyDescriptor)?.isStableField != false &&
                (declaration as? VariableDescriptor)?.isVar != true && owner?.hasStableIdentity != false
        }
        is Receiver, is LocalVersion -> {
            true
        }
        is ExpressionValue, is Contents, is StoredIn -> {
            false
        }
    }

// Value flow and writes through two names for the same object.
internal fun bind(source: CallbackValue?, destination: CallbackValue?): Sequence<Transfer> =
    if (source == null || destination == null) {
        emptySequence()
    } else {
        sequenceOf(
            source to destination,
            Contents(source) to Contents(destination),
            Contents(destination) to Contents(source),
        )
    }

internal val FunctionDescriptor.scopeInput: CallbackValue?
    get() = valueParameters.singleOrNull()?.run { Slot(original) }
        ?: Receiver(original).takeIf { extensionReceiverParameter != null }
