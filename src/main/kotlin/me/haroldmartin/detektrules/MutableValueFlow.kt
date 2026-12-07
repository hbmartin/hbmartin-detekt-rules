package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.ValueArgument
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.bindingContextUtil.getTargetFunctionDescriptor
import org.jetbrains.kotlin.resolve.source.getPsi
import org.jetbrains.kotlin.types.KotlinType
import java.util.IdentityHashMap

// `reportableType` gives a type reference's reported type, and `isReportedValue` tells whether a value is reported
// where it is made or cast, without following smart casts, which the smart-cast index itself is built for.
internal class MutableValueFlow(
    val bindingContext: BindingContext,
    languageVersionSettings: LanguageVersionSettings,
    private val reportableType: (KtTypeReference) -> KotlinType?,
    private val isReportedValue: (KtExpression) -> Boolean,
) {
    val controlFlow = LocalControlFlow(bindingContext, languageVersionSettings)
    val callbackSources by lazy(LazyThreadSafetyMode.NONE) {
        CallbackSources(
            bindingContext = bindingContext,
            schedules = CallbackSchedules(),
            collectionContents = controlFlow::collectionContents,
            hasUnknownDefinition = { controlFlow.registrationRead(it)?.hasUnknown == true },
        ) { read ->
            val registration = controlFlow.registrationRead(read)
            val variable = read.referencedVariable(bindingContext)
            registration?.values ?: variable?.let { descriptor ->
                callbackReferences(read.containingKtFile)
                    .definitions(read, descriptor)
                    .mapNotNull(KtExpression::boundValue)
                    .takeIf { values -> values.isNotEmpty() }
            }
        }
    }

    // A private memo cache for one file visit, the one place rule code may hold a mutable collection.
    @Suppress("AvoidMutableCollections")
    private val receiverSharing = IdentityHashMap<KtExpression, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val smartCasts = IdentityHashMap<KtDeclaration, SmartCastIndex>()

    @Suppress("AvoidMutableCollections")
    private val callbackFlows = IdentityHashMap<KtFunctionLiteral, ScopeCallbackFlow>()

    @Suppress("AvoidMutableCollections")
    private val callbackIndexes = IdentityHashMap<KtFile, CallbackReferences>()

    fun callbackFlow(literal: KtFunctionLiteral): ScopeCallbackFlow =
        callbackFlows.getOrPut(literal) { ScopeCallbackFlow(literal, this) }

    fun callbackReferences(file: KtFile): CallbackReferences =
        callbackIndexes.getOrPut(file) { CallbackReferences(file, this) }

    fun sharesReceiver(expression: KtExpression): Boolean =
        receiverSharing.getOrPut(expression) { expression.computeReceiverSharing(this) }

    fun smartCastIndex(declaration: KtDeclaration): SmartCastIndex = smartCasts.getOrPut(declaration) {
        SmartCastIndex(
            declaration = declaration,
            flow = this,
            reportableType = reportableType,
            isReportedValue = isReportedValue,
        )
    }
}

// How a value moves through expressions, so one collection is reported once however it is wrapped, chosen,
// or passed along. `enclosingResult` walks up to the expression a value becomes, and `valueParts` walks
// down to the expressions a value can come from. Keep the two in step.

// The expression whose value includes this one's: a wrapper, a chosen branch, a qualified expression whose
// selector is this one or shares this receiver, or the call that returns the lambda this one is the result of.
internal fun KtExpression.enclosingResult(flow: MutableValueFlow): KtExpression? = when (val enclosing = parent) {
    is KtParenthesizedExpression,
    is KtAnnotatedExpression,
    is KtLabeledExpression,
    is KtBinaryExpressionWithTypeRHS,
    is KtTryExpression,
    -> enclosing
    is KtPostfixExpression -> enclosing.takeIf { it.operationToken == KtTokens.EXCLEXCL }
    is KtBinaryExpression -> enclosing.takeIf { it.operationToken == KtTokens.ELVIS }
    is KtQualifiedExpression -> enclosing.takeIf { qualified ->
        qualified.selectorExpression == this || qualified.selectorExpression?.let(flow::sharesReceiver) == true
    }
    is KtBlockExpression -> enclosing.takeIf { it.statements.lastOrNull() == this }
    is KtContainerNode -> (enclosing.parent as? KtIfExpression)?.takeIf { it.condition != this }
    is KtWhenEntry -> enclosing.parent as? KtWhenExpression
    is KtCatchClause -> enclosing.parent as? KtTryExpression
    else -> lambdaResultCall(enclosing, flow.bindingContext)
}

// A lambda's body and its `return@label` values are the lambda's result, which a call such as `run` returns
// and a `by lazy { ... }` delegate makes the property's value.
private fun KtExpression.lambdaResultCall(enclosing: PsiElement?, bindingContext: BindingContext): KtExpression? =
    when (enclosing) {
        is KtFunctionLiteral -> enclosing.resultCall(bindingContext)
        is KtReturnExpression -> enclosing.takeIf { it.returnedExpression == this }
            ?.getTargetFunctionDescriptor(bindingContext)
            ?.run { source.getPsi() as? KtFunctionLiteral }
            ?.resultCall(bindingContext)
        else -> null
    }

// The expressions whose value can become this one's: the inverse of `enclosingResult`. A lambda is a function
// value of its own, so it has no parts; its results are parts of the call that returns them.
internal fun KtExpression.valueParts(flow: MutableValueFlow): List<KtExpression> = when (this) {
    is KtParenthesizedExpression,
    is KtAnnotatedExpression,
    is KtLabeledExpression,
    -> listOfNotNull(KtPsiUtil.deparenthesizeOnce(this)?.takeUnless { it == this })
    is KtBinaryExpressionWithTypeRHS -> listOf(left)
    is KtPostfixExpression -> listOfNotNull(baseExpression?.takeIf { operationToken == KtTokens.EXCLEXCL })
    is KtBinaryExpression -> listOfNotNull(left, right).takeIf { operationToken == KtTokens.ELVIS }.orEmpty()
    is KtIfExpression -> listOfNotNull(then, `else`)
    is KtWhenExpression -> entries.mapNotNull { it.expression }
    is KtTryExpression -> listOf(tryBlock) + catchClauses.mapNotNull { it.catchBody }
    is KtBlockExpression -> listOfNotNull(statements.lastOrNull())
    is KtQualifiedExpression -> listOfNotNull(
        selectorExpression,
        receiverExpression.takeIf { selectorExpression?.let(flow::sharesReceiver) == true },
    )
    is KtCallExpression -> returnedLambdaResults(flow.bindingContext)
    else -> emptyList()
}

// The results of the lambdas whose result this call returns or delegates, e.g. `mutableListOf(1)` in
// `run { mutableListOf(1) }` or `by lazy { mutableListOf(1) }`.
private fun KtCallExpression.returnedLambdaResults(bindingContext: BindingContext): List<KtExpression> = valueArguments
    .filter { yieldsResultOf(it, bindingContext) }
    .mapNotNull { it.lambdaLiteral() }
    .flatMap { it.resultExpressions(bindingContext) }

// This expression and every expression whose value can become its value.
internal fun KtExpression.valueSources(flow: MutableValueFlow): Sequence<KtExpression> =
    sequenceOf(this) + valueParts(flow).asSequence().flatMap { it.valueSources(flow) }

// The values a body produces: an expression body (a lambda's body is one) and each `return` that targets it.
internal fun KtDeclarationWithBody.resultExpressions(bindingContext: BindingContext): List<KtExpression> {
    val descriptor = bindingContext[BindingContext.DECLARATION_TO_DESCRIPTOR, this]
    val returned = collectDescendantsOfType<KtReturnExpression> { returnExpression ->
        descriptor != null && returnExpression.getTargetFunctionDescriptor(bindingContext) == descriptor
    }.mapNotNull { it.returnedExpression }
    return listOfNotNull(bodyExpression?.takeUnless { hasBlockBody() }) + returned
}

internal fun KtExpression.argumentCall(): Pair<KtCallExpression, KtValueArgument>? {
    val outer = generateSequence(this) { it.outerValueWrapper() }.lastOrNull()
    val argument = outer?.parent as? KtValueArgument ?: return null
    val call = ((argument.parent as? KtValueArgumentList)?.parent ?: argument.parent) as? KtCallExpression
    return call?.let { it to argument }
}

// The function literal passed as this argument, through labels, annotations, and parentheses.
internal fun ValueArgument.lambdaLiteral(): KtFunctionLiteral? =
    (KtPsiUtil.deparenthesize(getArgumentExpression()) as? KtLambdaExpression)?.functionLiteral

// The call whose result is this lambda's result, e.g. `run { ... }` or `by lazy { ... }`, but not `forEach { ... }`.
private fun KtFunctionLiteral.resultCall(bindingContext: BindingContext): KtCallExpression? {
    val (call, argument) = (parent as? KtLambdaExpression)?.argumentCall() ?: return null
    return call.takeIf { it.yieldsResultOf(argument, bindingContext) }
}
