package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getType

internal enum class ReceiverUse { READ, READ_CALLBACK, READ_RESULT, WRITE, RETAINED }

internal class ReceiverValueUses(private val bindingContext: BindingContext) {
    fun use(expression: KtExpression): ReceiverUse? {
        val value = expression.wrappedValue()
        return when (val parent = value.parent) {
            is KtProperty -> {
                ReceiverUse.RETAINED.takeIf { !parent.isLocal || parent.isVar || parent.initializer != value }
            }
            is KtBlockExpression -> {
                ReceiverUse.RETAINED.takeIf { bindingContext[BindingContext.USED_AS_EXPRESSION, value] == true }
            }
            is KtQualifiedExpression -> {
                parent.receiverUse(value)
            }
            is KtBinaryExpression -> {
                ReceiverUse.RETAINED.takeUnless { parent.writtenTarget() == value }
            }
            is KtCallExpression -> {
                if (parent.calleeExpression == value) read(parent) else ReceiverUse.RETAINED
            }
            else -> {
                ReceiverUse.RETAINED
            }
        }
    }

    fun isInDormantFunction(write: KtExpression, body: KtExpression): Boolean =
        write.parents.takeWhile { it != body }.filterIsInstance<KtFunction>().any { function ->
            val value = function.valueExpression.wrappedValue()
            val hasBinding = value.immutableInitializerBinding() != null
            hasBinding && terminals(value).all { terminal ->
                terminal != null && function.isAncestor(terminal, strict = false)
            }
        }

    private fun KtQualifiedExpression.receiverUse(value: KtExpression): ReceiverUse? {
        if (receiverExpression != value) return ReceiverUse.RETAINED
        val call = selectorExpression.getResolvedCall(bindingContext)
        val name = call.reflectiveMember()
        return if (selectorExpression is KtCallExpression) {
            when {
                name == "setter" || name == "set" -> ReceiverUse.WRITE
                name == "getter" || name in REFLECTIVE_READS || call?.functionValue() != null -> read(this)
                else -> ReceiverUse.RETAINED
            }
        } else {
            when (name) {
                "setter" -> handleUse(this, ReceiverUse.WRITE)
                "getter" -> handleUse(this, ReceiverUse.READ)
                "name" -> null
                null -> ReceiverUse.RETAINED.takeIf { call.runsGetterCode() }
                else -> ReceiverUse.RETAINED
            }
        }
    }

    private fun handleUse(expression: KtExpression, accessor: ReceiverUse): ReceiverUse? = terminals(expression)
        .mapNotNull { value ->
            val call = value?.let(::invocation)
            when {
                value == null -> ReceiverUse.RETAINED
                call != null -> if (accessor == ReceiverUse.WRITE) ReceiverUse.WRITE else read(call)
                value.isReflectiveNameRead() || value.isDiscarded() -> null
                else -> ReceiverUse.RETAINED
            }
        }
        .maxOrNull()

    // A kept result that can carry a callback, such as a list of them, may be invoked later.
    private fun read(result: KtExpression): ReceiverUse {
        val hasCallbackUse = result.getType(bindingContext).canCarryCallback() && terminals(result).any { value ->
            value == null || !value.isDiscarded() && !value.isReflectiveNameRead()
        }
        return if (hasCallbackUse) ReceiverUse.READ_CALLBACK else ReceiverUse.READ
    }

    fun invocation(expression: KtExpression): KtExpression? {
        val value = expression.wrappedValue()
        return when (val parent = value.parent) {
            is KtCallExpression -> {
                parent.takeIf { it.calleeExpression == value }
            }
            is KtQualifiedExpression -> {
                parent.takeIf { qualified ->
                    val call = qualified.selectorExpression.getResolvedCall(bindingContext)
                    qualified.receiverExpression == value && qualified.selectorExpression is KtCallExpression &&
                        (call?.functionValue() != null || call.reflectiveMember() in REFLECTIVE_READS)
                }
            }
            else -> {
                null
            }
        }
    }

    private fun KtExpression.isReflectiveNameRead(): Boolean {
        val parent = parent as? KtQualifiedExpression
        return parent?.receiverExpression == this && parent.selectorExpression !is KtCallExpression &&
            parent.selectorExpression.getResolvedCall(bindingContext).reflectiveMember() == "name"
    }

    private fun KtExpression.isDiscarded(): Boolean =
        parent is KtBlockExpression && bindingContext[BindingContext.USED_AS_EXPRESSION, this] != true

    // An immutable local only carries the original value to its reads. Null means the alias walk hit its bound.
    @Suppress("AvoidMutableCollections")
    private fun terminals(expression: KtExpression): Sequence<KtExpression?> = sequence {
        val pending = ArrayDeque(listOf(expression))
        val seen = mutableSetOf<KtExpression>()
        while (pending.isNotEmpty() && seen.size < MAX_ALIASES) {
            val value = pending.removeLast().wrappedValue()
            if (!seen.add(value)) continue
            val binding = value.immutableInitializerBinding()
            val variable = binding?.let { bindingContext[BindingContext.VARIABLE, it] }
            if (binding == null || variable == null) {
                yield(value)
            } else {
                pending.addAll(binding.readsOf(variable.original))
            }
        }
        if (pending.any { it.wrappedValue() !in seen }) yield(null)
    }

    // A local is read only inside the block or expression that declares it.
    private fun KtProperty.readsOf(variable: DeclarationDescriptor): List<KtNameReferenceExpression> {
        val name = name
        return parent.collectDescendantsOfType<KtNameReferenceExpression> { reference ->
            reference.getReferencedName() == name && reference.referencedVariable(bindingContext)?.original == variable
        }
    }
}

private fun KtExpression.immutableInitializerBinding(): KtProperty? =
    (parent as? KtProperty)?.takeIf { it.isLocal && !it.isVar && it.initializer == this }

private fun KtExpression.wrappedValue(): KtExpression =
    generateSequence(this, KtExpression::outerValueWrapper).lastOrNull() ?: this

private fun ResolvedCall<*>?.reflectiveMember(): String? {
    val name = ((this as? VariableAsFunctionResolvedCall)?.variableCall ?: this)?.callbackName.orEmpty()
    return name.takeIf { it.startsWith("kotlin.reflect.") }?.substringAfterLast('.')
}

// A property outside the standard library with its own getter, e.g. `val (() -> Unit).fire get() = this()`, runs code
// with the value as its receiver. An unresolved selector might too.
private fun ResolvedCall<*>?.runsGetterCode(): Boolean {
    val property = this?.resultingDescriptor as? PropertyDescriptor
    return this == null || property != null && !callbackName.startsWith("kotlin.") && property.getter?.isDefault != true
}

private val REFLECTIVE_READS = setOf("call", "callBy", "get", "invoke")

private const val MAX_ALIASES = 64

internal fun KtExpression.resultParts(): List<KtExpression> = when (this) {
    is KtBlockExpression -> listOfNotNull(statements.lastOrNull())
    is KtIfExpression -> listOfNotNull(then, `else`)
    is KtWhenExpression -> entries.mapNotNull { it.expression }
    is KtTryExpression -> listOf(tryBlock) + catchClauses.mapNotNull { it.catchBody }
    is KtBinaryExpressionWithTypeRHS -> listOf(left)
    is KtBinaryExpression -> listOfNotNull(left, right).takeIf { operationToken == KtTokens.ELVIS }.orEmpty()
    is KtPostfixExpression -> listOfNotNull(baseExpression).takeIf { operationToken == KtTokens.EXCLEXCL }.orEmpty()
    else -> emptyList()
}
