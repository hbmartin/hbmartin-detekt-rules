package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtContainerNodeForControlStructureBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall

internal enum class ClosureReach { PASSIVE, STORED, ACTIVE }

/**
 * Where a function value can go while an initializer or setter body runs. A value that is dropped cannot run. One
 * kept only as the root's stored value runs only if another initializer reads it, and that read is checked where it
 * occurs. A dormant call such as `listOf`, `to`, `lazy`, a sequence stage, or a SAM constructor passes its inputs on
 * to its own result. Any other use may run the value.
 */
@Suppress("TooManyFunctions")
internal class ReceiverClosureFlow(private val bindingContext: BindingContext, private val uses: ReceiverValueUses) {
    private sealed interface Step {
        data class Done(val reach: ClosureReach) : Step

        data class Follow(val values: List<KtExpression>) : Step
    }

    @Suppress("AvoidMutableCollections")
    private val reaches = mutableMapOf<Pair<KtExpression, KtExpression>, ClosureReach>()

    @Suppress("AvoidMutableCollections")
    private val localReads = mutableMapOf<DeclarationDescriptor, List<KtExpression>>()

    @Suppress("AvoidMutableCollections")
    fun reach(value: KtExpression, root: KtExpression): ClosureReach = reaches.getOrPut(value to root) {
        walk(value, root, mutableSetOf())
    }

    // A revisited value adds nothing new. A walk past its bound may reach anything.
    @Suppress("AvoidMutableCollections")
    private fun walk(value: KtExpression, root: KtExpression, seen: MutableSet<KtExpression>): ClosureReach = when {
        !seen.add(value) -> {
            ClosureReach.PASSIVE
        }
        seen.size > MAX_CLOSURE_STEPS -> {
            ClosureReach.ACTIVE
        }
        else -> {
            uses.terminals(value).map { terminal ->
                when (val step = terminal?.step(root)) {
                    null -> ClosureReach.ACTIVE
                    is Step.Done -> step.reach
                    is Step.Follow -> step.values.maxOfOrNull { walk(it, root, seen) } ?: ClosureReach.PASSIVE
                }
            }.maxOrNull() ?: ClosureReach.PASSIVE
        }
    }

    // The first rule that applies decides where this value goes next. Anything `use` sees is a possible call.
    private fun KtExpression.step(root: KtExpression): Step {
        val carriers = if (this == root || isDropped() || isForcedLazy()) null else carriers()
        return when {
            this == root -> Step.Done(ClosureReach.STORED)
            isDropped() -> Step.Done(ClosureReach.PASSIVE)
            isForcedLazy() -> Step.Done(ClosureReach.ACTIVE)
            carriers != null -> Step.Follow(carriers)
            uses.use(this) == null -> Step.Done(ClosureReach.PASSIVE)
            else -> Step.Done(ClosureReach.ACTIVE)
        }
    }

    private fun KtExpression.isDropped(): Boolean =
        parent is KtBlockExpression && bindingContext[BindingContext.USED_AS_EXPRESSION, this] != true

    // `use` sees reading Lazy.value as passive, but it runs the supplier.
    private fun KtExpression.isForcedLazy(): Boolean {
        val access = parent as? KtQualifiedExpression
        val selector = access?.selectorExpression as? KtNameReferenceExpression
        val property = selector?.propertyAccess(bindingContext)?.resultingDescriptor
        return access?.receiverExpression == this && property?.matchesOrOverrides(LAZY_VALUE_PROPERTIES) == true
    }

    private fun KtExpression.carriers(): List<KtExpression>? {
        val holder = branchHolder() ?: lambdaResultCall() ?: dormantResult()
        return holder?.let(::listOf) ?: mutableLocal()?.let(::readsOf)
    }

    // The block, if, when, try, or elvis expression whose value this result can be.
    private fun KtExpression.branchHolder(): KtExpression? {
        val enclosing = when (val direct = parent) {
            is KtContainerNodeForControlStructureBody, is KtWhenEntry, is KtCatchClause -> direct.parent
            else -> direct
        }
        return (enclosing as? KtExpression)?.takeIf { it !is KtFunctionLiteral && this in it.resultParts() }
    }

    // A value a lambda argument returns is handed to the call, which can return it, as `run { ... }` does. As in the
    // rest of the receiver scan, the call is assumed not to invoke a returned function value itself.
    private fun KtExpression.lambdaResultCall(): KtExpression? {
        val literal = (parent as? KtFunctionLiteral)?.takeIf { it.bodyExpression == this }
        return (literal?.parent as? KtLambdaExpression)?.argumentCall()?.first
    }

    // A dormant call keeps this argument, operand, or receiver in its result.
    private fun KtExpression.dormantResult(): KtExpression? {
        val argument = argumentCall()?.first
        val operator = (parent as? KtBinaryExpression)?.takeIf {
            it.writtenTarget() == null && it.operationToken != KtTokens.ELVIS
        }
        val access = (parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == this }
        val (result, call) = when {
            argument != null -> argument to argument.getResolvedCall(bindingContext)
            operator != null -> operator to operator.getResolvedCall(bindingContext)
            access != null -> access to access.selectorExpression.getResolvedCall(bindingContext)
            else -> null to null
        }
        return result?.takeIf { call?.isDormantWrapper() == true }
    }

    private fun ResolvedCall<*>.isDormantWrapper(): Boolean =
        callbackName == RESULT_SUCCESS || callbackTiming(bindingContext) == CallbackTiming.DORMANT

    private fun KtExpression.mutableLocal(): VariableDescriptor? {
        val binding = parent as? KtExpression
        return binding?.takeIf { it.boundValue() == this }?.localBinding(bindingContext)?.takeIf { it.isVar }
    }

    // Every read of a mutable local can see any value written to it.
    private fun readsOf(variable: VariableDescriptor): List<KtExpression> = localReads.getOrPut(variable.original) {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(variable.original) as? KtProperty
        val name = declaration?.name
        declaration?.parent?.collectDescendantsOfType<KtNameReferenceExpression> { it.getReferencedName() == name }
            .orEmpty()
            .filter { read ->
                val assignment = read.parent as? KtBinaryExpression
                val isOverwritten = assignment?.operationToken == KtTokens.EQ && assignment.left == read
                !isOverwritten && read.referencedVariable(bindingContext)?.original == variable.original
            }
    }
}

internal const val RESULT_SUCCESS = "kotlin.Result.Companion.success"
internal val LAZY_VALUE_PROPERTIES = setOf("kotlin.Lazy.value")
private const val MAX_CLOSURE_STEPS = 64
