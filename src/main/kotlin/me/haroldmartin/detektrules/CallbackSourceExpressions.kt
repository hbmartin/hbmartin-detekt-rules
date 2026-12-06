package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeAsSequence
import org.jetbrains.kotlin.resolve.sam.SamConstructorDescriptor
import org.jetbrains.kotlin.resolve.scopes.receivers.ExpressionReceiver
import org.jetbrains.kotlin.types.typeUtil.supertypes

internal fun KtExpression.callbackFunction(context: BindingContext): KtFunction? = when (this) {
    is KtLambdaExpression -> functionLiteral
    is KtNamedFunction -> this
    is KtCallableReferenceExpression -> callableReference.getResolvedCall(context)?.calledFunction()
    else -> null
}

internal fun KtExpression.callbackInputs(isContained: Boolean, context: BindingContext): List<KtExpression> =
    when (this) {
        is KtCallExpression -> {
            val call = getResolvedCall(context)
            call?.inputs(isContained, context).orEmpty() + valueArguments.filter { returnsResultOf(it, context) }
                .flatMap { it.lambdaLiteral()?.resultExpressions(context).orEmpty() }
        }
        is KtBinaryExpression -> {
            binaryInputs(isContained, context)
        }
        is KtPostfixExpression -> {
            listOfNotNull(baseExpression.takeIf { operationToken == KtTokens.EXCLEXCL })
        }
        is KtQualifiedExpression -> {
            listOfNotNull(selectorExpression)
        }
        is KtBinaryExpressionWithTypeRHS -> {
            listOf(left)
        }
        is KtBlockExpression -> {
            listOfNotNull(statements.lastOrNull())
        }
        is KtIfExpression -> {
            listOfNotNull(then, `else`)
        }
        is KtWhenExpression -> {
            entries.mapNotNull { it.expression }
        }
        is KtTryExpression -> {
            listOf(tryBlock) + catchClauses.mapNotNull { it.catchBody }
        }
        // An object keeps its methods. Calling the object itself resolves to the method it overrides.
        is KtObjectLiteralExpression -> {
            if (isContained) exposedMethods(context) else emptyList()
        }
        else -> {
            emptyList()
        }
    }

// An escaping anonymous object can be called through its named types. Unexposed helpers need a normal call edge.
internal fun KtObjectLiteralExpression.exposedMethods(context: BindingContext): List<KtNamedFunction> {
    val expected = context[BindingContext.EXPECTED_EXPRESSION_TYPE, this]
    val exposed = expected?.takeUnless { KotlinBuiltIns.isAnyOrNullableAny(it) }
        ?.let { type ->
            (type.supertypes() + type).mapNotNull { it.constructor.declarationDescriptor?.original }.toSet()
        }
    val declared = objectDeclaration.declarations.filterIsInstance<KtNamedFunction>()
    val entries = declared.filter { function ->
        val descriptor = context[BindingContext.FUNCTION, function]
        descriptor?.overriddenTreeAsSequence(false).orEmpty().any { method ->
            method.visibility in EXPOSED_VISIBILITIES &&
                (exposed == null || method.containingDeclaration.original in exposed)
        }
    }
    val protectedOverrides = declared.filter {
        context[BindingContext.FUNCTION, it]?.visibility == DescriptorVisibilities.PROTECTED
    }
    if (protectedOverrides.isEmpty()) return entries
    val receiver = context[BindingContext.CLASS, objectDeclaration]
    val methods = receiver?.unsubstitutedMemberScope
    val callable = methods?.getFunctionNames().orEmpty().flatMap { name ->
        methods?.getContributedFunctions(name, NoLookupLocation.FROM_IDE).orEmpty()
    }.filter { method ->
        method.overriddenTreeAsSequence(true).any { candidate ->
            candidate.visibility in EXPOSED_VISIBILITIES &&
                (exposed == null || candidate.containingDeclaration.original in exposed)
        }
    }
    val hooks = receiver?.let {
        protectedHooks(overrides = protectedOverrides, callable = callable, receiver = it, context = context)
    }.orEmpty()
    return (entries + hooks).distinct()
}

private val EXPOSED_VISIBILITIES = setOf(DescriptorVisibilities.PUBLIC, DescriptorVisibilities.INTERNAL)

private fun ResolvedCall<*>.inputs(isContained: Boolean, context: BindingContext): List<KtExpression> = when {
    isContained && (callbackName in PACKAGING_CALLS || callbackName in CONCATENATIONS) -> {
        arguments() + listOfNotNull((extensionReceiver as? ExpressionReceiver)?.expression)
    }
    resultingDescriptor.original is SamConstructorDescriptor -> {
        arguments()
    }
    isContained && (isSequenceStage || callbackName in DEFERRED_CALLS) -> {
        sequenceInputs(context)
    }
    else -> {
        emptyList()
    }
}

private fun KtBinaryExpression.binaryInputs(isContained: Boolean, context: BindingContext): List<KtExpression> = when {
    operationToken == KtTokens.ELVIS -> {
        listOfNotNull(left, right)
    }
    isContained && operationToken in KtTokens.AUGMENTED_ASSIGNMENTS -> {
        listOfNotNull(left, right.takeIf { retainsCompoundOperand(context) })
    }
    isContained && operationReference.getResolvedCall(context)?.callbackName in CONCATENATIONS -> {
        listOfNotNull(left, right)
    }
    isContained -> {
        pairOperands(context).orEmpty().filterNotNull()
    }
    else -> {
        emptyList()
    }
}

// The result holds both the receiver's elements and the added ones. Removals such as `minus` keep neither.
private val CONCATENATIONS = setOf(
    "kotlin.collections.plus",
    "kotlin.collections.plusElement",
    "kotlin.sequences.plus",
    "kotlin.sequences.plusElement",
)

private fun ResolvedCall<*>.sequenceInputs(context: BindingContext): List<KtExpression> {
    val arguments = valueArguments.filterKeys { it.original.type.fqNameString == SEQUENCE }
    val upstream = arguments.values.flatMap { it.arguments }.mapNotNull { it.getArgumentExpression() }
    val receiver = expressionReceiver.takeIf { extensionReceiver?.run { type.fqNameString } == SEQUENCE }
    return listOfNotNull(receiver) + callbackArguments(context) + upstream
}
