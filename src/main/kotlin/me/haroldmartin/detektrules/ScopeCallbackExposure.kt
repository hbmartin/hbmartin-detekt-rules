package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.ConstructorDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.resolve.scopes.receivers.ReceiverValue
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.typeUtil.makeNotNullable

// Null means there is no recognized receiver block and the caller should use ordinary exposure rules.
internal fun KtCallExpression.receiverBlockStoresCallback(value: KtExpression, flow: MutableValueFlow): Boolean? {
    val context = flow.bindingContext
    val literal = valueArguments.singleOrNull()?.lambdaLiteral()?.takeIf { it.isAncestor(value, strict = true) }
    val function = literal?.let { context[BindingContext.FUNCTION, it] }
    return if (returnsUnchangedReceiver(context) && literal != null && function != null) {
        flow.callbackFlow(literal).storesCallback(value, function, getResolvedCall(context)?.extensionReceiver)
    } else {
        null
    }
}

internal fun KtExpression.hasImplicitReceiverOf(function: FunctionDescriptor, bindingContext: BindingContext): Boolean =
    getResolvedCall(bindingContext)?.run {
        (extensionReceiver as? ImplicitReceiver)?.declarationDescriptor == function ||
            (dispatchReceiver as? ImplicitReceiver)?.declarationDescriptor == function
    } == true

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

// Value transfers inside one scope block, indexed by their source. Merely reading a value never writes to another
// input of the same expression. Contents are separate so a store through an alias still reaches the original object.
internal class ScopeCallbackFlow(private val literal: KtFunctionLiteral, private val flow: MutableValueFlow) {
    private val bindingContext = flow.bindingContext
    private val transfers = literal.bodyExpression
        ?.let { body -> sequenceOf(body) + body.collectDescendantsOfType<KtExpression>().asSequence() }
        .orEmpty()
        .flatMap(::transfersFrom)
        .filter { (source, destination) -> source != destination }
        .groupBy({ it.first }, { it.second })

    fun storesCallback(value: KtExpression, function: FunctionDescriptor, input: ReceiverValue?): Boolean {
        val original = input?.node(bindingContext)?.takeIf { it.hasStableIdentity }
        val targets = listOfNotNull(function.scopeInput, original).map(::Contents).toSet()
        return reaches(value.node(bindingContext), targets)
    }

    fun returnsComponent(variable: VariableDescriptor): Boolean {
        val targets = literal.resultExpressions(bindingContext).map { it.node(bindingContext) }.toSet()
        return reaches(Slot(variable.original), targets)
    }

    // Keep long alias chains off the JVM stack and visit each value only once.
    private fun reaches(source: CallbackValue, targets: Set<CallbackValue>): Boolean {
        buildSet {
            val explore = DeepRecursiveFunction<CallbackValue, Boolean> { current ->
                current in targets || add(current) && transfers[current].orEmpty().any { callRecursive(it) }
            }
            return explore(source)
        }
    }

    private fun transfersFrom(expression: KtExpression): Sequence<Transfer> {
        val destination = expression.node(bindingContext)
        val parts = expression.valueParts(flow)
        // A single result preserves identity. Joining alternative results as aliases would merge distinct objects.
        val alias = (expression as? KtQualifiedExpression)?.selectorExpression ?: parts.singleOrNull()
        val results = parts.asSequence().flatMap { part ->
            val source = part.node(bindingContext)
            if (part == alias) bind(source, destination) else sequenceOf(source to destination)
        }
        val transfers = when (expression) {
            is KtProperty -> {
                val variable = bindingContext[BindingContext.VARIABLE, expression]?.original
                bind(expression.initializer?.node(bindingContext), variable?.let(::Slot))
            }
            is KtNameReferenceExpression -> {
                val owner = expression.getQualifiedExpressionForSelector()?.receiverExpression
                val property = expression.referencedVariable(bindingContext)
                val source = property?.let { owner?.constructorPropertySource(it, bindingContext) }
                bind(source?.node(bindingContext), destination)
            }
            is KtBinaryExpression -> {
                expression.binaryTransfers()
            }
            is KtCallExpression -> {
                expression.getResolvedCall(bindingContext)?.let { expression.callTransfers(it) }.orEmpty()
            }
            is KtLambdaExpression, is KtNamedFunction -> {
                expression.collectDescendantsOfType<KtNameReferenceExpression>().asSequence()
                    .map { it.node(bindingContext) to destination }
            }
            else -> {
                emptySequence()
            }
        }
        val owner = (destination as? Slot)?.owner
        val contents = sequenceOf(Contents(destination) to destination) +
            sequenceOfNotNull(owner?.let { Contents(destination) to Contents(it) })
        return contents + results + transfers
    }

    private fun KtBinaryExpression.binaryTransfers(): Sequence<Transfer> {
        val target = KtPsiUtil.deparenthesize(left)
        val value = right?.node(bindingContext)
        return when {
            operationToken !in KtTokens.ALL_ASSIGNMENTS -> {
                operationReference.getResolvedCall(bindingContext)?.let { callTransfers(it) }.orEmpty()
            }
            target == null || value == null || !isExecuted() -> {
                emptySequence()
            }
            target is KtArrayAccessExpression -> {
                sequenceOfNotNull(target.arrayExpression?.run { value to Contents(node(bindingContext)) })
            }
            else -> {
                val destination = target.node(bindingContext)
                val owner = (destination as? Slot)?.owner
                bind(value, destination) + sequenceOfNotNull(owner?.let { value to Contents(it) })
            }
        }
    }

    private fun KtExpression.callTransfers(call: ResolvedCall<out CallableDescriptor>): Sequence<Transfer> {
        val name = call.resultingDescriptor.original.fqNameSafe.asString()
        val receiver = call.extensionReceiver?.node(bindingContext)
        val arguments = call.valueArgumentsByIndex.orEmpty()
            .flatMap { it.arguments }
            .mapNotNull { it.getArgumentExpression() }
        val destination = node(bindingContext)
        return when {
            name in SCOPE_FUNCTIONS -> {
                val scope = scopeTransfers(name, receiver, arguments)
                if (name in RECEIVER_RESULTS) scope + bind(receiver, destination) else scope
            }
            name in ITERATION_FUNCTIONS -> {
                if (isExecuted()) iterationTransfers(receiver, arguments.singleOrNull()) else emptySequence()
            }
            else -> {
                val receivers = listOfNotNull(receiver, call.dispatchReceiver?.node(bindingContext))
                val inputs = receivers + arguments.map { it.node(bindingContext) }
                val result = if (call.resultingDescriptor.returnType.canCarryCallback()) {
                    inputs.asSequence().map { it to destination }
                } else {
                    emptySequence()
                }
                result + if (isExecuted()) call.possibleStores(inputs) else emptySequence()
            }
        }
    }

    private fun scopeTransfers(
        name: String,
        receiver: CallbackValue?,
        arguments: List<KtExpression>,
    ): Sequence<Transfer> {
        val body = (KtPsiUtil.deparenthesize(arguments.lastOrNull()) as? KtLambdaExpression)?.functionLiteral
        val input = if (name == "kotlin.with") arguments.firstOrNull()?.node(bindingContext) else receiver
        return bind(input, body?.let { bindingContext[BindingContext.FUNCTION, it]?.scopeInput })
    }

    private fun iterationTransfers(input: CallbackValue?, argument: KtExpression?): Sequence<Transfer> =
        when (val action = KtPsiUtil.deparenthesize(argument)) {
            is KtLambdaExpression -> {
                val function = bindingContext[BindingContext.FUNCTION, action.functionLiteral]
                val parameter = function?.run { valueParameters.singleOrNull() }
                sequenceOfNotNull(if (input != null && parameter != null) input to Slot(parameter.original) else null)
            }
            is KtCallableReferenceExpression -> {
                val call = action.callableReference.getResolvedCall(bindingContext)
                val receiver = call?.run { (extensionReceiver ?: dispatchReceiver)?.node(bindingContext) }
                call?.possibleStores(listOfNotNull(receiver, input)).orEmpty()
            }
            else -> {
                emptySequence()
            }
        }

    // An opaque call may store an input on another object it was given. For known standard-library operations,
    // only model stores for collection mutators. Constructors transfer values to their result.
    private fun ResolvedCall<out CallableDescriptor>.possibleStores(inputs: List<CallbackValue>): Sequence<Transfer> {
        val descriptor = resultingDescriptor
        val isStdlib = descriptor.original.fqNameSafe.asString().startsWith("kotlin.")
        return when {
            descriptor is ConstructorDescriptor -> {
                emptySequence()
            }
            isStdlib -> {
                val receiver = (extensionReceiver ?: dispatchReceiver)?.node(bindingContext)
                if (receiver != null && descriptor.matchesOrOverrides(COLLECTION_STORES)) {
                    inputs.asSequence().filterNot { it == receiver }.map { it to Contents(receiver) }
                } else {
                    emptySequence()
                }
            }
            else -> {
                inputs.asSequence().flatMap { target ->
                    inputs.asSequence().filterNot { it == target }.map { it to Contents(target) }
                }
            }
        }
    }

    // Effects of a nested function value run only when this scope invokes it through a recognized call.
    private fun KtExpression.isExecuted(): Boolean = parents.takeWhile { it != literal }.all { parent ->
        when (parent) {
            is KtNamedFunction -> {
                false
            }
            is KtFunctionLiteral -> {
                parent.isInvoked(bindingContext)
            }
            else -> {
                true
            }
        }
    }
}

private fun KtFunctionLiteral.isInvoked(bindingContext: BindingContext): Boolean {
    val (call, argument) = (parent as? KtLambdaExpression)?.argumentCall() ?: return false
    val name = call.resolvedDescriptor(bindingContext)?.run { original.fqNameSafe.asString() }
    return name in SCOPE_FUNCTIONS || name in ITERATION_FUNCTIONS || call.returnsResultOf(argument, bindingContext)
}

private fun KtExpression.node(bindingContext: BindingContext): CallbackValue =
    when (val expression = KtPsiUtil.deparenthesize(this) ?: this) {
        is KtBinaryExpressionWithTypeRHS -> {
            expression.left.node(bindingContext)
        }
        is KtThisExpression -> {
            val receiver = bindingContext[BindingContext.THIS_REFERENCE_TARGET, expression.instanceReference]
            receiver?.run { Receiver(containingDeclaration.original) } ?: ExpressionValue(expression)
        }
        is KtNameReferenceExpression -> {
            expression.slot(bindingContext) ?: ExpressionValue(expression)
        }
        is KtQualifiedExpression -> {
            val selector = expression.selectorExpression as? KtNameReferenceExpression
            selector?.slot(bindingContext) ?: ExpressionValue(expression)
        }
        else -> {
            ExpressionValue(expression)
        }
    }

private fun KtNameReferenceExpression.slot(bindingContext: BindingContext): Slot? {
    val variable = referencedVariable(bindingContext) ?: return null
    val qualified = getQualifiedExpressionForSelector()
    val owner = qualified?.run { receiverExpression.node(bindingContext) }
        ?: getResolvedCall(bindingContext)?.run { (extensionReceiver ?: dispatchReceiver)?.node(bindingContext) }
    return Slot(variable.original, owner)
}

private fun ReceiverValue.node(bindingContext: BindingContext): CallbackValue? = when (this) {
    is ExpressionReceiver -> {
        expression.node(bindingContext)
    }
    is ImplicitReceiver -> {
        Receiver(declarationDescriptor.original)
    }
    else -> {
        null
    }
}

private sealed interface CallbackValue
private data class ExpressionValue(val expression: KtExpression) : CallbackValue
private data class Receiver(val declaration: DeclarationDescriptor) : CallbackValue
private data class Slot(val declaration: DeclarationDescriptor, val owner: CallbackValue? = null) : CallbackValue
private data class Contents(val value: CallbackValue) : CallbackValue
private typealias Transfer = Pair<CallbackValue, CallbackValue>

// A second read through a custom getter or mutable property may name a different receiver.
private val CallbackValue.hasStableIdentity: Boolean
    get() = if (this is Slot) {
        val property = declaration as? PropertyDescriptor
        val isStable = property?.run { !isVar && modality == Modality.FINAL && getter?.isDefault == true } != false
        isStable && owner?.hasStableIdentity != false
    } else {
        this is Receiver
    }

// Binding a value also makes the two references aliases for stores to the bound object.
private fun bind(source: CallbackValue?, destination: CallbackValue?): Sequence<Transfer> =
    if (source == null || destination == null) {
        emptySequence()
    } else {
        sequenceOf(
            source to destination,
            Contents(source) to Contents(destination),
            Contents(destination) to Contents(source),
        )
    }

private val FunctionDescriptor.scopeInput: CallbackValue?
    get() = valueParameters.singleOrNull()?.run { Slot(original) }
        ?: Receiver(original).takeIf { extensionReceiverParameter != null }

private fun KotlinType?.canCarryCallback(): Boolean = this?.run {
    val type = makeNotNullable()
    !KotlinBuiltIns.isUnit(type) && !KotlinBuiltIns.isNothing(type) &&
        !KotlinBuiltIns.isPrimitiveType(type) && !KotlinBuiltIns.isString(type)
} != false

private fun <T : Any> sequenceOfNotNull(value: T?): Sequence<T> = value?.let { sequenceOf(it) }.orEmpty()

private val RECEIVER_RESULTS = setOf("kotlin.apply", "kotlin.also")
private val SCOPE_FUNCTIONS = RECEIVER_RESULTS + setOf("kotlin.let", "kotlin.run", "kotlin.with")
private val ITERATION_FUNCTIONS = setOf("kotlin.collections.forEach", "kotlin.sequences.forEach")
private val COLLECTION_STORES = setOf(
    "kotlin.collections.MutableCollection.add",
    "kotlin.collections.MutableCollection.addAll",
    "kotlin.collections.MutableList.add",
    "kotlin.collections.MutableList.addAll",
    "kotlin.collections.MutableList.set",
    "kotlin.collections.MutableMap.put",
    "kotlin.collections.MutableMap.putAll",
    "kotlin.collections.set",
)
