package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.types.KotlinType

// Null means there is no recognized receiver block and the caller should use ordinary exposure rules.
internal fun KtCallExpression.receiverBlock(value: KtExpression, flow: MutableValueFlow): ScopeCallbackFlow? {
    val context = flow.bindingContext
    val literal = valueArguments.singleOrNull()?.lambdaLiteral()?.takeIf { it.isAncestor(value, strict = true) }
    return if (returnsUnchangedReceiver(context) && literal != null) {
        flow.callbackFlow(literal)
    } else {
        null
    }
}

// In a let that destructures a known Pair, only the component containing this callback can forward it.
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
    val variable = component?.let { context[BindingContext.VARIABLE, it] }
    return component == null || variable != null && !flow.callbackFlow(literal).returnsComponent(variable)
}

// Keep values and object contents distinct so reading an item cannot install it on another input.
internal class ScopeCallbackFlow(private val literal: KtFunctionLiteral, private val flow: MutableValueFlow) {
    private val bindingContext = flow.bindingContext
    private val values = CallbackValues(flow)
    private val calls = ScopeCallbackCalls(flow, values)
    private val publications = flow.callbackSources()
    private val receiver = (literal.parent as? KtLambdaExpression)?.argumentCall()?.first
        ?.getResolvedCall(bindingContext)
        ?.extensionReceiver
    private val execution = CallbackExecution(root = literal, flow = flow, values = values) { expressions ->
        expressions.asSequence().flatMap(::transfersFrom) + localAliases(expressions)
    }
    private val storageTargets = (
        listOfNotNull(bindingContext[BindingContext.FUNCTION, literal]?.scopeInput) +
            values.receiver(receiver).filter { it.hasStableIdentity }
        ).map(::Contents).toSet()
    private val resultTargets by lazy(LazyThreadSafetyMode.NONE) {
        literal.resultExpressions(bindingContext).map(values::node).toSet()
    }
    private val storage by lazy(LazyThreadSafetyMode.NONE) { execution.graph(storageTargets) }
    private val result by lazy(LazyThreadSafetyMode.NONE) { execution.graph(resultTargets) }

    fun stores(value: KtExpression, signature: CallbackSignature): Boolean =
        storage.reaches(source = values.node(value), targets = storageTargets, signature = signature)

    fun returnsComponent(variable: VariableDescriptor): Boolean = result.reaches(Slot(variable.original), resultTargets)

    private fun transfersFrom(expression: KtExpression): Sequence<Transfer> {
        val destination = values.node(expression)
        val parts = expression.valueParts(flow)
        // A single result preserves identity. Alternative results must never share contents with each other.
        val alias = (expression as? KtQualifiedExpression)?.selectorExpression ?: parts.singleOrNull()
        val results = parts.asSequence().flatMap { part ->
            val source = values.node(part)
            if (part == alias) {
                bind(source, destination)
            } else {
                sequenceOf(source to destination) + componentTransfers(source, destination)
            }
        }
        val transfers = when (expression) {
            is KtNameReferenceExpression -> {
                val owner = expression.getQualifiedExpressionForSelector()?.receiverExpression
                val property = expression.referencedVariable(bindingContext)
                val source = property?.let { owner?.constructorPropertySource(it, bindingContext) }
                bind(source?.let(values::node), destination)
            }
            is KtBinaryExpression -> {
                expression.binaryTransfers()
            }
            is KtCallExpression, is KtArrayAccessExpression -> {
                expression.getResolvedCall(bindingContext)?.let { calls.transfers(expression, it) }.orEmpty()
            }
            is KtCallableReferenceExpression -> {
                val callable = expression.resolvedDescriptor(bindingContext)
                    ?.run { DescriptorToSourceUtils.descriptorToDeclaration(original) as? KtNamedFunction }
                sequenceOfNotNull(expression.receiverExpression?.let { values.node(it) to destination }) +
                    sequenceOfNotNull(callable?.let { values.node(it) to destination })
            }
            is KtLambdaExpression, is KtObjectLiteralExpression -> {
                expression.collectDescendantsOfType<KtNameReferenceExpression>().asSequence()
                    .map { values.node(it) to destination }
            }
            else -> {
                emptySequence()
            }
        }
        return storedContents(expression, destination) + results + transfers
    }

    private fun storedContents(expression: KtExpression, destination: CallbackValue): Sequence<Transfer> {
        val pair = expression.pairOperands(bindingContext)?.getOrNull(1)
        val value = sequenceOfNotNull(pair?.let { values.node(it) to PairValues(destination) })
        return sequenceOf(Contents(destination) to destination) + value + fieldContents(expression)
    }

    private fun fieldContents(expression: KtExpression): Sequence<Transfer> =
        values.retainedFieldSlots(expression).asSequence().flatMap { slot ->
            val type = expression.storageType()
            val stored = store(Contents(slot), slot.owner, type)
            // Separate reads of an unstable field have distinct receiver identities.
            stored + if (slot.hasUnstableProperty) {
                store(Contents(ExpressionValue(expression)), slot.owner, type)
            } else {
                emptySequence()
            }
        }

    // A local binding's value is followed at its reads instead. `x += y` on a property assigns the operator's result.
    private fun KtBinaryExpression.binaryTransfers(): Sequence<Transfer> {
        val target = KtPsiUtil.deparenthesize(left)
        val isLocal = localBinding(bindingContext) != null
        return when {
            operationToken == KtTokens.ELVIS -> {
                emptySequence()
            }
            operationToken != KtTokens.EQ -> {
                val isReassignment = bindingContext[BindingContext.VARIABLE_REASSIGNMENT, this] == true
                val operator = operationReference.getResolvedCall(bindingContext)
                    ?.let { calls.transfers(this, it) }
                    .orEmpty()
                operator + if (isReassignment && !isLocal) assign(target, values.node(this)) else emptySequence()
            }
            isLocal -> {
                emptySequence()
            }
            else -> {
                val source = right
                val retained = source?.let(publications::retainedCopyElements)
                if (retained == null) {
                    assign(target, source?.let(values::node))
                } else {
                    retained.asSequence().flatMap { assign(target, values.node(it)) }
                }
            }
        }
    }

    private fun assign(target: KtExpression?, value: CallbackValue?): Sequence<Transfer> = when {
        target == null || value == null -> {
            emptySequence()
        }
        target is KtArrayAccessExpression -> {
            val operator = bindingContext[BindingContext.INDEXED_LVALUE_SET, target]?.resultingDescriptor
            target.arrayExpression?.let { array ->
                values.identities(array).asSequence().flatMap { owner ->
                    val stored = (value to MapValues(owner)).takeIf { operator?.storesMapIndex() == true }
                    sequenceOf(value to Contents(owner)) + sequenceOfNotNull(stored)
                }
            }.orEmpty()
        }
        else -> {
            values.identities(target).asSequence().flatMap { destination ->
                sequenceOf(value to destination) + componentTransfers(value, destination) +
                    store(value, (destination as? Slot)?.owner, target.storageType())
            }
        }
    }

    private fun KtExpression.storageType(): KotlinType? =
        getResolvedCall(bindingContext)?.run { resultingDescriptor.returnType } ?: getType(bindingContext)

    // Follow local definitions at their evaluation sites, including a val that snapshots a mutable variable.
    private fun localAliases(expressions: Collection<KtExpression>): Sequence<Transfer> = buildSet {
        val edges = this
        val scopeReceiver = (receiver as? ExpressionReceiver)?.expression
        buildSet<KtNameReferenceExpression> {
            val walk = DeepRecursiveFunction<KtNameReferenceExpression, Unit> { read ->
                val variable = read.referencedVariable(bindingContext)
                if (variable != null && add(read)) {
                    val definitions = flow.callbackReferences(read.containingKtFile).definitions(read, variable)
                    definitions.forEach { definition ->
                        val input = definition.boundValue()
                        val slot = values.definition(definition, variable)
                        edges.addAll(bind(input?.let(values::node), slot))
                        if (definitions.size > 1) {
                            val destination = values.node(read)
                            edges.add(slot to destination)
                            edges.add(Contents(destination) to Contents(slot))
                            edges.addAll(componentTransfers(slot, destination))
                        }
                        (KtPsiUtil.deparenthesize(input) as? KtNameReferenceExpression)?.let { callRecursive(it) }
                    }
                }
            }
            (expressions.asSequence() + sequenceOfNotNull(scopeReceiver))
                .filterIsInstance<KtNameReferenceExpression>()
                .forEach { walk(it) }
        }
    }.asSequence()
}

internal fun store(source: CallbackValue, owner: CallbackValue?, type: KotlinType?): Sequence<Transfer> =
    if (owner != null) {
        val destination = StoredIn(owner, type)
        sequenceOf(source to destination, destination to Contents(owner))
    } else {
        emptySequence()
    }

internal fun <T : Any> sequenceOfNotNull(value: T?): Sequence<T> = value?.let { sequenceOf(it) }.orEmpty()
