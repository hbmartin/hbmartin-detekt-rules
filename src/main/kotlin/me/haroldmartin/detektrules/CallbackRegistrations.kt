package me.haroldmartin.detektrules

import org.jetbrains.kotlin.cfg.pseudocode.Pseudocode
import org.jetbrains.kotlin.cfg.pseudocode.instructions.Instruction
import org.jetbrains.kotlin.cfg.pseudocode.instructions.eval.CallInstruction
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
import org.jetbrains.kotlin.psi.KtPsiUtil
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
    private val copies = writes.keys.mapNotNull { site ->
        val source = (site.element as? KtBinaryExpression)?.right
        readSlot(source)?.let { site to it }
    }.toMap()
    private val exposed = instructions.filterIsInstance<CallInstruction>().mapNotNull { site ->
        val call = site.resolvedCall
        val retained = call.arguments().mapNotNull(::readSlot).toSet()
        retained.takeIf { it.isNotEmpty() && !call.callbackName.startsWith("kotlin.") }?.let { site to it }
    }.toMap()
    private val overwritten = writes.values.groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys
    private data class Survival(val instruction: Instruction, val slot: CallbackSlot)
    private val visibility = LocalFlowWorklist<Survival, Boolean>(false, ::survives)

    fun slotAt(site: Instruction): CallbackSlot? = writes[site]

    fun copiedFrom(site: Instruction): CallbackSlot? = copies[site]

    fun publishedAt(site: Instruction): Set<CallbackSlot> = exposed[site].orEmpty()

    fun canPublish(site: Instruction): Boolean = slotAt(site)?.let { canPublishAfter(site, it) } != false

    fun canPublishAfter(site: Instruction, slot: CallbackSlot): Boolean =
        slot !in overwritten || visibility.resolve(site.localSuccessors().map { Survival(it, slot) }).any { it }

    private fun survives(point: Survival, fact: FlowFacts<Survival, Boolean>): Boolean {
        val (instruction, slot) = point
        return when {
            slot in publishedAt(instruction) -> {
                true
            }
            writes[instruction] == slot && copiedFrom(instruction) != slot -> {
                false
            }
            copiedFrom(instruction) == slot -> {
                val destination = slotAt(instruction)
                instruction.localSuccessors().any { next ->
                    fact[Survival(next, slot)] || destination?.let { fact[Survival(next, it)] } == true
                }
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
        return slot(write.left, isRead = false)
    }

    private fun readSlot(expression: KtExpression?): CallbackSlot? = slot(expression, isRead = true)

    private fun slot(expression: KtExpression?, isRead: Boolean): CallbackSlot? {
        val value = KtPsiUtil.deparenthesize(expression)
        val selector = if (value is KtQualifiedExpression) value.selectorExpression else value
        val access = selector.getResolvedCall(bindingContext)
        val property = (access?.resultingDescriptor as? PropertyDescriptor)?.takeIf {
            it.isOrdinarySetter() && (!isRead || it.getter?.isDefault == true)
        }
        val owner = access?.run { dispatchReceiver?.scopeLiteral(bindingContext) }
        return if (owner != null && property != null && fresh.getOrPut(owner) { owner.isFreshScope() }) {
            CallbackSlot(owner, property.original)
        } else {
            null
        }
    }

    private fun KtFunctionLiteral.isFreshScope(): Boolean {
        val descriptor = bindingContext[BindingContext.FUNCTION, this] ?: return false
        val source = descriptor.scopeReceiver(bindingContext)
        val constructor = source?.valueCall()?.resolvedDescriptor(bindingContext) as? ClassConstructorDescriptor
        val isLeakedByCall = bodyExpression?.collectDescendantsOfType<KtCallExpression>().orEmpty().any { call ->
            val resolved = call.getResolvedCall(bindingContext)
            val dispatch = resolved?.dispatchReceiver?.scopeLiteral(bindingContext)
            val extension = resolved?.extensionReceiver?.scopeLiteral(bindingContext)
            dispatch == this || extension == this
        }
        val isLeakedByThis = bodyExpression?.collectDescendantsOfType<KtThisExpression>().orEmpty().any { value ->
            val target = bindingContext[BindingContext.THIS_REFERENCE_TARGET, value.instanceReference]
            target?.run { containingDeclaration.original } == descriptor.original && !value.isQualifiedReceiver()
        }
        return constructor?.isLocalConstruction(bindingContext) == true && !isLeakedByCall && !isLeakedByThis
    }
}

private fun KtExpression.isQualifiedReceiver(): Boolean = (parent as? KtQualifiedExpression)?.receiverExpression == this

internal fun Instruction.localSuccessors(): List<Instruction> = nextInstructions.filter { it.owner == owner }

private fun PropertyDescriptor.isOrdinarySetter(): Boolean = modality == Modality.FINAL && setter?.isDefault == true

// A constructor with opaque initialization could have published its receiver before the scope call.
private fun ClassConstructorDescriptor.isLocalConstruction(bindingContext: BindingContext): Boolean {
    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(constructedClass) as? KtClass ?: return false
    val hasCustomInitializer = declaration.declarations.any { member ->
        member is KtAnonymousInitializer || (member as? KtProperty)?.run {
            hasDelegate() || initializer?.usesReceiver(bindingContext) == true
        } == true
    }
    val isPlainClass = declaration.superTypeListEntries.isEmpty() && !hasCustomInitializer
    return isPrimary && constructedClass.modality == Modality.FINAL && isPlainClass
}

private fun KtExpression.usesReceiver(bindingContext: BindingContext): Boolean {
    val hasThis = this is KtThisExpression || collectDescendantsOfType<KtThisExpression>().isNotEmpty()
    val hasReceiverCall = (listOf(this) + collectDescendantsOfType<KtCallExpression>()).any {
        it.getResolvedCall(bindingContext)?.dispatchReceiver is ImplicitReceiver
    }
    return hasThis || hasReceiverCall
}

private fun ReceiverValue.scopeLiteral(bindingContext: BindingContext): KtFunctionLiteral? = when (this) {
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
