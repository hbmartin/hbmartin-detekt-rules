package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver

// An apply/also result can expose a callback from its block only when the callback can reach its receiver. Null means
// the expression is outside a recognized receiver block, so the caller must use the ordinary exposure rules.
internal fun KtCallExpression.receiverBlockStoresCallback(value: KtExpression, flow: MutableValueFlow): Boolean? {
    val context = flow.bindingContext
    val literal = valueArguments.singleOrNull()?.lambdaLiteral()?.takeIf { it.isAncestor(value, strict = true) }
    val function = literal?.let { context[BindingContext.FUNCTION, it] }
    if (!returnsUnchangedReceiver(context) || literal == null || function == null) return null

    val receiver = ScopeReceiver(function, getQualifiedExpressionForSelector()?.receiverExpression, context)
    val hasStoringCall = literal.collectDescendantsOfType<KtCallExpression>().any { call ->
        val arguments = call.valueArguments.mapNotNull { it.getArgumentExpression() }
        (receiver.includes(call) || arguments.any(receiver::includes)) &&
            arguments.any { it.maySupplyValue(flow) { source -> source == value } }
    }
    val hasStoringAssignment = literal.collectDescendantsOfType<KtBinaryExpression> {
        it.operationToken in KtTokens.ALL_ASSIGNMENTS
    }.any { assignment ->
        assignment.left?.let(receiver::includes) == true &&
            assignment.right?.maySupplyValue(flow) { it == value } == true
    }
    return hasStoringCall || hasStoringAssignment
}

internal fun KtExpression.hasImplicitReceiverOf(function: FunctionDescriptor, bindingContext: BindingContext): Boolean =
    getResolvedCall(bindingContext)?.run {
        (extensionReceiver as? ImplicitReceiver)?.declarationDescriptor == function ||
            (dispatchReceiver as? ImplicitReceiver)?.declarationDescriptor == function
    } == true

// An expression can name the scope receiver or a member of it, including through a stable local alias.
private class ScopeReceiver(
    private val function: FunctionDescriptor,
    input: KtExpression?,
    private val context: BindingContext,
) {
    private val inputVariable = (KtPsiUtil.deparenthesize(input) as? KtNameReferenceExpression)
        ?.referencedVariable(context)
        ?.original

    fun includes(expression: KtExpression): Boolean {
        val path = generateSequence(KtPsiUtil.deparenthesize(expression)) { current ->
            val owner = when (current) {
                is KtQualifiedExpression -> current.receiverExpression
                is KtArrayAccessExpression -> current.arrayExpression
                else -> current.getQualifiedExpressionForSelector()?.receiverExpression
                    ?: current.stableInitializer(context)
            }
            KtPsiUtil.deparenthesize(owner)
        }
        return path.take(MAX_ALIAS_STEPS).any { current ->
            val variable = (current as? KtNameReferenceExpression)?.referencedVariable(context)?.original
            current.directlyRefersToReceiverOf(function, context) || current.hasImplicitReceiverOf(function, context) ||
                variable != null && variable == inputVariable
        }
    }
}

// In a let that destructures a known Pair, only references to the component containing this callback can forward it.
internal fun KtQualifiedExpression.discardsPairComponent(
    value: KtExpression,
    selector: KtCallExpression,
    flow: MutableValueFlow,
): Boolean {
    val context = flow.bindingContext
    val isLet = selector.resolvedDescriptor(context)?.run { original.fqNameSafe.asString() } == "kotlin.let"
    val literal = selector.valueArguments.singleOrNull()?.lambdaLiteral()?.takeIf { isLet }
    val components = literal?.valueParameters?.singleOrNull()?.destructuringDeclaration?.entries
    val index = receiverExpression.pairOperands(context)?.run {
        indexOfFirst { it?.isAncestor(value, strict = false) == true }.takeIf { it >= 0 }
    }
    if (literal == null || components == null || index == null) return false

    val component = components.getOrNull(index)?.takeUnless { it.nameIdentifier?.text == "_" }
    val variable = component?.let { context[BindingContext.VARIABLE, it]?.original }
    return component == null || variable != null && literal.resultExpressions(context).none { result ->
        result.maySupplyValue(flow) { source ->
            (source as? KtNameReferenceExpression)?.referencedVariable(context)?.original == variable
        }
    }
}

// Follow known value-producing parts. For an opaque call or a returned function, a matching value or reference inside
// the expression may be forwarded or captured. Stable aliases are followed with the same bound as other source walks.
private fun KtExpression.maySupplyValue(
    flow: MutableValueFlow,
    aliases: Set<KtExpression> = emptySet(),
    matches: (KtExpression) -> Boolean,
): Boolean {
    val parts = valueParts(flow)
    return matches(this) || when {
        parts.isNotEmpty() -> parts.any { it.maySupplyValue(flow, aliases, matches) }
        this is KtNameReferenceExpression -> aliasMaySupplyValue(flow, aliases, matches)
        else -> collectDescendantsOfType<KtExpression>().any {
            matches(it) || it is KtNameReferenceExpression && it.aliasMaySupplyValue(flow, aliases, matches)
        }
    }
}

private fun KtNameReferenceExpression.aliasMaySupplyValue(
    flow: MutableValueFlow,
    aliases: Set<KtExpression>,
    matches: (KtExpression) -> Boolean,
): Boolean = aliases.size < MAX_ALIAS_STEPS && this !in aliases &&
    stableInitializer(flow.bindingContext)?.maySupplyValue(flow, aliases + this, matches) == true
