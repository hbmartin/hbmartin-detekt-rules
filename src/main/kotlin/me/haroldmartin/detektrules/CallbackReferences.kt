package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtValueArgumentName
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.types.KotlinType
import java.util.IdentityHashMap

// Index each reference once, even when many callback signatures share a body.
internal class CallbackReferences(file: KtFile, private val flow: MutableValueFlow) {
    private val bindingContext = flow.bindingContext
    private val reads = file.collectDescendantsOfType<KtNameReferenceExpression> { it.parent !is KtValueArgumentName }
        .mapNotNull { read -> read.referencedVariable(bindingContext)?.run { original to read } }
        .groupBy({ it.first }, { it.second })

    private val reassigned by lazy(LazyThreadSafetyMode.NONE) {
        file.collectDescendantsOfType<KtExpression>().mapNotNull { it.writtenLocal(bindingContext)?.original }.toSet()
    }

    @Suppress("AvoidMutableCollections")
    private val results = IdentityHashMap<KtDeclaration, Map<KtCallExpression, Set<KotlinType>>>()

    fun receiverResults(declaration: KtDeclaration, type: KotlinType): Map<KtCallExpression, Set<KotlinType>> =
        results.getOrPut(declaration) {
            declaration.resultValue(bindingContext)?.findReceiverResults(type).orEmpty()
        }

    fun definitions(reference: KtNameReferenceExpression, variable: VariableDescriptor): Set<KtExpression> {
        val property = (DescriptorToSourceUtils.descriptorToDeclaration(variable) as? KtProperty)?.takeIf { it.isLocal }
        return if (variable.isVar && variable.original in reassigned) {
            flow.controlFlow.reachingWrites(reference, variable)
        } else {
            setOfNotNull(property)
        }
    }

    // A copy has a new binding, but only reads reached by that copy can carry the original callback.
    fun carriers(definition: KtExpression, variable: VariableDescriptor): Set<KtNameReferenceExpression> = buildSet {
        val walk = DeepRecursiveFunction<Pair<KtExpression, VariableDescriptor>, Unit> { (source, descriptor) ->
            reads[descriptor.original].orEmpty().forEach { read ->
                if (source in definitions(read, descriptor) && add(read)) {
                    read.copyBinding(bindingContext)?.let { callRecursive(it) }
                }
            }
        }
        walk(definition to variable)
    }

    // A saved local can be the result even when its initializer is outside the result expression's subtree.
    private fun KtExpression.findReceiverResults(type: KotlinType): Map<KtCallExpression, Set<KotlinType>> {
        val result = this
        return buildSet {
            val calls = this
            buildSet<Pair<KtExpression, KotlinType>> {
                val walk = DeepRecursiveFunction<Pair<KtExpression, KotlinType>, Unit> { route ->
                    val (value, expected) = route
                    if (add(route)) {
                        if (value is KtCallExpression && value.returnsUnchangedReceiver(bindingContext)) {
                            calls.add(value to expected)
                        }
                        value.resultRoutes(expected, flow).forEach { callRecursive(it) }
                        val read = value as? KtNameReferenceExpression
                        read?.referencedVariable(bindingContext)?.let { variable ->
                            definitions(read, variable).mapNotNull { it.boundValue() }
                                .forEach { callRecursive(it to expected) }
                        }
                    }
                }
                walk(result to type)
            }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, types) -> types.toSet() }
    }
}

// A compound reassignment such as `x += y` binds `x` to the operator's result, like `x = x + y`.
internal fun KtExpression.localBinding(bindingContext: BindingContext): VariableDescriptor? = when (this) {
    is KtProperty -> {
        bindingContext[BindingContext.VARIABLE, this]?.takeIf { isLocal }
    }
    is KtBinaryExpression -> {
        writtenLocal(bindingContext)?.takeIf {
            operationToken == KtTokens.EQ || bindingContext[BindingContext.VARIABLE_REASSIGNMENT, this] == true
        }
    }
    else -> {
        null
    }
}

// The expression whose value a binding holds. For `x += y` that is the whole expression.
internal fun KtExpression.boundValue(): KtExpression? = when (this) {
    is KtProperty -> {
        initializer
    }
    is KtBinaryExpression -> {
        if (operationToken == KtTokens.EQ) right else takeIf { operationToken in KtTokens.AUGMENTED_ASSIGNMENTS }
    }
    else -> {
        null
    }
}

// The expression an assignment, `+=`, `++`, or `--` writes.
internal fun KtExpression.writtenTarget(): KtExpression? = when (this) {
    is KtBinaryExpression -> left.takeIf { operationToken in KtTokens.ALL_ASSIGNMENTS }
    is KtUnaryExpression -> baseExpression.takeIf { operationToken in UPDATES }
    else -> null
}

private fun KtExpression.writtenLocal(bindingContext: BindingContext): VariableDescriptor? {
    val reference = KtPsiUtil.deparenthesize(writtenTarget()) as? KtNameReferenceExpression
    return reference?.referencedVariable(bindingContext)?.takeIf { it.isVar && it !is PropertyDescriptor }
}

private fun KtNameReferenceExpression.copyBinding(
    bindingContext: BindingContext,
): Pair<KtExpression, VariableDescriptor>? {
    val value = generateSequence<KtExpression>(this) { it.outerValueWrapper() }.lastOrNull()
    val binding = value?.parent as? KtExpression
    // `x += y` copies the value of x into its result.
    val isCompoundOperand = binding is KtBinaryExpression && binding.left == value && binding.boundValue() == binding
    val isCopied = binding?.boundValue() == value || isCompoundOperand
    return binding?.localBinding(bindingContext)?.takeIf { isCopied }?.let { binding to it }
}

private val UPDATES = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)
