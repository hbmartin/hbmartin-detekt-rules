package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.WriteValueInstruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.special.SubroutineExitInstruction
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue

internal data class CallbackSlot(val owner: KtFunctionLiteral, val property: PropertyDescriptor)

// Strong overwrites apply only to ordinary setters on a receiver kept private until the scope call returns.
internal class CallbackRegistrations(
    instructions: Collection<Instruction>,
    private val bindingContext: BindingContext,
    private val entries: Map<Pseudocode, List<LocalInvocation>>,
) {
    @Suppress("AvoidMutableCollections")
    private val fresh = mutableMapOf<KtFunctionLiteral, Boolean>()
    private val writes = instructions.filterIsInstance<WriteValueInstruction>()
        .mapNotNull { site -> slot(site)?.let { site to it } }
        .toMap()
    private val overwritten = writes.values.groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys
    private data class Survival(val instruction: Instruction, val slot: CallbackSlot)
    private val visibility = LocalFlowWorklist<Survival, Boolean>(false, ::survives)

    fun slotAt(site: Instruction): CallbackSlot? = writes[site]

    fun canPublish(site: Instruction): Boolean = slotAt(site)?.let { canPublishAfter(site, it) } != false

    fun canPublishAfter(site: Instruction, slot: CallbackSlot): Boolean =
        slot !in overwritten || visibility.resolve(site.localSuccessors().map { Survival(it, slot) }).any { it }

    private fun survives(point: Survival, fact: FlowFacts<Survival, Boolean>): Boolean {
        val (instruction, slot) = point
        return when {
            writes[instruction] == slot -> {
                false
            }
            instruction is SubroutineExitInstruction && instruction.isError -> {
                false
            }
            instruction is SubroutineExitInstruction && instruction.owner.correspondingElement == slot.owner -> {
                true
            }
            instruction is SubroutineExitInstruction -> {
                entries[instruction.owner].orEmpty().any { invocation ->
                    invocation.site.localSuccessors().any { fact[Survival(it, slot)] }
                }
            }
            else -> {
                instruction.localSuccessors().any { fact[Survival(it, slot)] }
            }
        }
    }

    private fun slot(site: WriteValueInstruction): CallbackSlot? {
        val write = (site.element as? KtBinaryExpression)?.takeIf { it.operationToken == KtTokens.EQ } ?: return null
        val left = write.left
        val selector = if (left is KtQualifiedExpression) left.selectorExpression else left
        val access = selector.getResolvedCall(bindingContext)
        val property = (access?.resultingDescriptor as? PropertyDescriptor)?.takeIf { it.isOrdinarySetter() }
        val owner = access?.run { dispatchReceiver?.scopeLiteral() }
        return if (owner != null && property != null && fresh.getOrPut(owner) { owner.isFreshScope() }) {
            CallbackSlot(owner, property.original)
        } else {
            null
        }
    }

    private fun PropertyDescriptor.isOrdinarySetter(): Boolean = modality == Modality.FINAL && setter?.isDefault == true

    private fun ReceiverValue.scopeLiteral(): KtFunctionLiteral? = when (this) {
        is ImplicitReceiver -> {
            DescriptorToSourceUtils.descriptorToDeclaration(declarationDescriptor) as? KtFunctionLiteral
        }
        is ExpressionReceiver -> {
            val reference = (expression as? KtThisExpression)?.instanceReference
            val target = reference?.let { bindingContext[BindingContext.THIS_REFERENCE_TARGET, it] }
            target?.run { DescriptorToSourceUtils.descriptorToDeclaration(containingDeclaration) } as? KtFunctionLiteral
        }
        else -> {
            null
        }
    }

    private fun KtFunctionLiteral.isFreshScope(): Boolean {
        val descriptor = bindingContext[BindingContext.FUNCTION, this] ?: return false
        val source = descriptor.scopeReceiver(bindingContext)
        val constructor = source?.valueCall()?.resolvedDescriptor(bindingContext) as? ClassConstructorDescriptor
        val isLeakedByCall = bodyExpression?.collectDescendantsOfType<KtCallExpression>().orEmpty().any { call ->
            val resolved = call.getResolvedCall(bindingContext)
            resolved?.dispatchReceiver?.scopeLiteral() == this || resolved?.extensionReceiver?.scopeLiteral() == this
        }
        val isLeakedByThis = bodyExpression?.collectDescendantsOfType<KtThisExpression>().orEmpty().any { value ->
            val target = bindingContext[BindingContext.THIS_REFERENCE_TARGET, value.instanceReference]
            target?.run { containingDeclaration.original } == descriptor.original && !value.isQualifiedReceiver()
        }
        return constructor?.isLocalConstruction() == true && !isLeakedByCall && !isLeakedByThis
    }

    // A constructor with opaque initialization could have published its receiver before the scope call.
    private fun ClassConstructorDescriptor.isLocalConstruction(): Boolean {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(constructedClass) as? KtClass ?: return false
        val hasCustomInitializer = declaration.declarations.any { member ->
            member is KtAnonymousInitializer || (member as? KtProperty)?.initializer?.usesReceiver() == true
        }
        val isPlainClass = declaration.superTypeListEntries.isEmpty() && !hasCustomInitializer
        return isPrimary && constructedClass.modality == Modality.FINAL && isPlainClass
    }

    private fun KtExpression.usesReceiver(): Boolean {
        val hasThis = this is KtThisExpression || collectDescendantsOfType<KtThisExpression>().isNotEmpty()
        val hasReceiverCall = (listOf(this) + collectDescendantsOfType<KtCallExpression>()).any {
            it.getResolvedCall(bindingContext)?.dispatchReceiver is ImplicitReceiver
        }
        return hasThis || hasReceiverCall
    }
}

private fun KtExpression.isQualifiedReceiver(): Boolean = (parent as? KtQualifiedExpression)?.receiverExpression == this

internal fun Instruction.localSuccessors(): List<Instruction> = nextInstructions.filter { it.owner == owner }
