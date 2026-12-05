package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorUtils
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
    return literal.flowStatements(context).connects(
        isSource = { statement -> statement.expression.isAncestor(value, strict = false) },
        isTarget = { statement -> statement.parts.any(receiver::includes) },
    )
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
    // A lambda's expression body is its whole block, whose value is that of its last statement.
    val results = literal.resultExpressions(context).map { result ->
        (result as? KtBlockExpression)?.takeIf { it == literal.bodyExpression }?.run { statements.lastOrNull() }
            ?: result
    }
    return component == null || variable != null && !literal.flowStatements(context).connects(
        isSource = { statement -> variable in statement.names },
        isTarget = { statement -> results.any { statement.expression.isAncestor(it, strict = false) } },
    )
}

// The statements of a scope lambda, each with the variables and local declarations it declares or names.
private fun KtFunctionLiteral.flowStatements(context: BindingContext): List<FlowStatement> =
    bodyExpression?.statements.orEmpty().map { FlowStatement(it, context) }

// Statements that share a name may pass a value between them, so a value reaches a target through any chain of them.
// A statement is taken whole: whatever it calls or stores, any value in it may reach any other part of it.
private fun List<FlowStatement>.connects(
    isSource: (FlowStatement) -> Boolean,
    isTarget: (FlowStatement) -> Boolean,
): Boolean {
    val reached = generateSequence(filter(isSource)) { current ->
        val names = current.flatMap { it.names }.toSet()
        filter { it in current || it.names.any(names::contains) }.takeIf { it.size > current.size }
    }.lastOrNull().orEmpty()
    return reached.any(isTarget)
}

private class FlowStatement(val expression: KtExpression, context: BindingContext) {
    val parts = (listOf(expression) + expression.collectDescendantsOfType<KtExpression>()).distinct()

    val names: Set<DeclarationDescriptor> = run {
        val declared = parts.filterIsInstance<KtNamedDeclaration>()
            .mapNotNull { context[BindingContext.DECLARATION_TO_DESCRIPTOR, it] }
        val named = parts.filterIsInstance<KtNameReferenceExpression>()
            .mapNotNull { context[BindingContext.REFERENCE_TARGET, it] }
            .filter { it is VariableDescriptor || DescriptorUtils.isLocal(it) }
        (declared + named).map { it.original }.toSet()
    }
}
