@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaImplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaSmartCastedReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaReceiverParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.ValueArgument
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import java.util.IdentityHashMap

// How a value moves through expressions, so one collection is reported once however it is wrapped, chosen, or
// passed along. `enclosingResult` walks up to the expression a value becomes, and `valueParts` walks down to the
// expressions a value can come from. Keep the two in step. Only the structure of single expressions is followed:
// values are not traced through variables, smart casts, or callbacks.
internal class CollectionValueFlow(val session: KaSession) {
    // A private memo cache for one file visit, the one place rule code may hold a mutable collection.
    @Suppress("AvoidMutableCollections")
    private val receiverSharing = IdentityHashMap<KtExpression, Boolean>()

    // This selector's result is its receiver, or a view backed by it, so the two are one collection.
    fun sharesReceiver(expression: KtExpression): Boolean =
        receiverSharing.getOrPut(expression) { session.computeReceiverSharing(expression, this) }

    // The expression whose value includes this one's: a wrapper, a chosen branch, a qualified expression whose
    // selector is this one or shares this receiver, or the call that returns the lambda this one is the result of.
    fun enclosingResult(expression: KtExpression): KtExpression? = when (val enclosing = expression.parent) {
        is KtParenthesizedExpression,
        is KtAnnotatedExpression,
        is KtLabeledExpression,
        is KtBinaryExpressionWithTypeRHS,
        is KtTryExpression,
        -> enclosing as? KtExpression

        is KtPostfixExpression -> enclosing.takeIf { it.operationToken == KtTokens.EXCLEXCL }

        is KtBinaryExpression -> enclosing.takeIf { it.operationToken == KtTokens.ELVIS }

        is KtQualifiedExpression -> enclosing.takeIf { qualified ->
            qualified.selectorExpression == expression ||
                qualified.selectorExpression?.let(::sharesReceiver) == true
        }

        is KtBlockExpression -> enclosing.takeIf { it.statements.lastOrNull() == expression }

        is KtContainerNode -> (enclosing.parent as? KtIfExpression)?.takeIf { it.condition != expression }

        is KtWhenEntry -> enclosing.parent as? KtWhenExpression

        is KtCatchClause -> enclosing.parent as? KtTryExpression

        else -> lambdaResultCall(expression, enclosing)
    }

    // The expressions whose value can become this one's: the inverse of `enclosingResult`. A lambda is a function
    // value of its own, so it has no parts; its results are parts of the call that returns them.
    fun valueParts(expression: KtExpression): List<KtExpression> = when (expression) {
        is KtParenthesizedExpression,
        is KtAnnotatedExpression,
        is KtLabeledExpression,
        -> listOfNotNull(KtPsiUtil.deparenthesizeOnce(expression)?.takeUnless { it == expression })

        is KtBinaryExpressionWithTypeRHS -> listOf(expression.left)

        is KtPostfixExpression -> listOfNotNull(
            expression.baseExpression?.takeIf { expression.operationToken == KtTokens.EXCLEXCL },
        )

        is KtBinaryExpression -> listOfNotNull(expression.left, expression.right)
            .takeIf { expression.operationToken == KtTokens.ELVIS }
            .orEmpty()

        is KtIfExpression -> listOfNotNull(expression.then, expression.`else`)

        is KtWhenExpression -> expression.entries.mapNotNull { it.expression }

        is KtTryExpression -> listOf(expression.tryBlock) + expression.catchClauses.mapNotNull { it.catchBody }

        is KtBlockExpression -> listOfNotNull(expression.statements.lastOrNull())

        is KtQualifiedExpression -> listOfNotNull(
            expression.selectorExpression,
            expression.receiverExpression.takeIf { expression.selectorExpression?.let(::sharesReceiver) == true },
        )

        is KtCallExpression -> returnedLambdaResults(expression)

        else -> emptyList()
    }

    // This expression and every expression whose value can become its value.
    fun valueSources(expression: KtExpression): Sequence<KtExpression> =
        sequenceOf(expression) + valueParts(expression).asSequence().flatMap(::valueSources)

    // The values a body produces: an expression body (a lambda's body is one) and each `return` that targets it.
    fun resultExpressions(declaration: KtDeclarationWithBody): List<KtExpression> {
        val returned = declaration.collectDescendantsOfType<KtReturnExpression> { returnExpression ->
            returnTarget(returnExpression) == declaration
        }.mapNotNull { it.returnedExpression }
        return listOfNotNull(declaration.bodyExpression?.takeUnless { declaration.hasBlockBody() }) + returned
    }

    // The declaration a `return` leaves: a function, accessor, or labeled lambda.
    fun returnTarget(expression: KtReturnExpression): PsiElement? = with(session) { expression.resolveSymbol()?.psi }

    // The value of this call, or of the property it delegates, is the result of the lambda passed as this argument.
    fun yieldsResultOf(call: KtCallExpression, argument: ValueArgument): Boolean {
        val delegate = generateSequence<KtExpression>(call) { it.outerValueWrapper() }.lastOrNull()
        val property = (delegate?.parent as? KtPropertyDelegate)?.parent as? KtProperty
        val isLazyInitializer = property != null && session.standardLazyDelegate(property) == delegate &&
            session.isFunctionArgument(call, argument)
        return isLazyInitializer || session.returnsResultOf(call, argument)
    }

    // The extension or lambda whose implicit receiver this call shares, e.g. `subList(0, 1)` inside
    // `fun MutableList<Int>.trim()` or `list.run { ... }`.
    fun sharedImplicitReceiver(expression: KtExpression): KaSymbol? {
        val receiver = session.implicitReceiverOf(expression)
        val isShared = receiver != null &&
            expression.getQualifiedExpressionForSelector() == null &&
            sharesReceiver(expression)
        return receiver.takeIf { isShared }
    }

    // A lambda's body and its `return@label` values are the lambda's result, which a call such as `run` returns
    // and a `by lazy { ... }` delegate makes the property's value.
    private fun lambdaResultCall(expression: KtExpression, enclosing: PsiElement?): KtExpression? = when (enclosing) {
        is KtFunctionLiteral -> resultCall(enclosing)

        is KtReturnExpression -> (enclosing.takeIf { it.returnedExpression == expression }?.let(::returnTarget))
            ?.let { it as? KtFunctionLiteral }
            ?.let(::resultCall)

        else -> null
    }

    // The results of the lambdas whose result this call returns or delegates, e.g. `mutableListOf(1)` in
    // `run { mutableListOf(1) }` or `by lazy { mutableListOf(1) }`.
    private fun returnedLambdaResults(call: KtCallExpression): List<KtExpression> = call.valueArguments
        .filter { yieldsResultOf(call, it) }
        .mapNotNull { it.lambdaLiteral() }
        .flatMap(::resultExpressions)

    // The call whose result is this lambda's result, e.g. `run { ... }` or `by lazy { ... }`, but not
    // `forEach { ... }`.
    private fun resultCall(literal: KtFunctionLiteral): KtCallExpression? {
        val (call, argument) = (literal.parent as? KtLambdaExpression)?.argumentCall() ?: return null
        return call.takeIf { yieldsResultOf(it, argument) }
    }
}

private fun KaSession.computeReceiverSharing(expression: KtExpression, flow: CollectionValueFlow): Boolean {
    val callable = resolvedCallableOf(expression)
    val isScopeFunction = callable?.receiverParameter != null && callable.fqNameString in SCOPE_FUNCTION_FQ_NAMES
    return callable?.let { matchesOrOverrides(it, RECEIVER_SHARING_FQ_NAMES) } == true ||
        (isScopeFunction && (expression as? KtCallExpression)?.let { lambdaMayReturnReceiver(it, flow) } == true)
}

// `let` and `run` share their receiver when some result of their lambda can be that receiver.
private fun KaSession.lambdaMayReturnReceiver(call: KtCallExpression, flow: CollectionValueFlow): Boolean {
    val literal = call.valueArguments.singleOrNull()?.lambdaLiteral() ?: return false
    return flow.resultExpressions(literal).asSequence()
        .flatMap(flow::valueSources)
        .any { directlyRefersToReceiverOf(it, literal) || flow.sharedImplicitReceiver(it) == literal.symbol }
}

// This is the lambda's parameter or receiver: `it`, a named parameter, or `this`.
internal fun KaSession.directlyRefersToReceiverOf(expression: KtExpression, literal: KtFunctionLiteral): Boolean {
    val target = when (expression) {
        is KtNameReferenceExpression -> expression.resolveToCall()?.successfulVariableAccessCall()?.symbol
        is KtThisExpression -> expression.resolveSymbol()
        else -> null
    }
    val function = literal.symbol
    val receivers = listOfNotNull(function.valueParameters.singleOrNull(), function.receiverParameter)
    return target != null && target in receivers
}

// The function a call or the property an access resolves to.
internal fun KaSession.resolvedCallableOf(expression: KtExpression): KaCallableSymbol? {
    val call = expression.resolveToCall()
    return call?.successfulFunctionCallOrNull()?.symbol ?: call?.successfulVariableAccessCall()?.symbol
}

// The declaration that owns the implicit receiver a call uses: an extension function, a lambda, or a class.
private fun KaSession.implicitReceiverOf(expression: KtExpression): KaSymbol? {
    val info = expression.resolveToCall()
    val call = info?.successfulFunctionCallOrNull() ?: info?.successfulVariableAccessCall()
    val receiver = (call?.extensionReceiver ?: call?.dispatchReceiver)?.unwrapSmartCast() as? KaImplicitReceiverValue
    return when (val symbol = receiver?.symbol) {
        is KaReceiverParameterSymbol -> symbol.owningCallableSymbol
        else -> symbol
    }
}

private fun KaReceiverValue.unwrapSmartCast(): KaReceiverValue = (this as? KaSmartCastedReceiverValue)?.original ?: this

// A known forwarding call can return the result of a lambda whose result type matches the call's type parameter.
private fun KaSession.returnsResultOf(call: KtCallExpression, argument: ValueArgument): Boolean {
    val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
        ?.takeIf { it.symbol.fqNameString in RESULT_FORWARDING_FQ_NAMES }
        ?: return false
    val parameterType = argument.getArgumentExpression()?.let { resolved.valueArgumentMapping[it] }?.symbol?.returnType
    val lambdaResult = (parameterType as? KaFunctionType)?.returnType as? KaTypeParameterType
    val typeParameter = resolved.symbol.returnType as? KaTypeParameterType
    return typeParameter != null && lambdaResult?.symbol == typeParameter.symbol
}

private fun KaSession.isFunctionArgument(call: KtCallExpression, argument: ValueArgument): Boolean {
    val mapping = call.resolveToCall()?.successfulFunctionCallOrNull()?.valueArgumentMapping
    val parameter = argument.getArgumentExpression()?.let { mapping?.get(it) }
    return parameter?.symbol?.returnType is KaFunctionType
}

// The full delegate expression is the reporting site, even if the factory call is qualified or wrapped. Only the
// standard `Lazy.getValue` without a `provideDelegate` makes the lambda's result the property's value.
internal fun KaSession.standardLazyDelegate(property: KtProperty): KtExpression? {
    val delegate = property.delegateExpression ?: return null
    val factory = delegate.valueCall()?.let { resolvedFunction(it) }
    val call = property.delegate?.resolveCall()
    val getter = call?.takeIf { it.provideDelegateCall == null }?.valueGetterCall?.symbol
    val isStandardGetter = getter?.fqNameString == "kotlin.getValue" &&
        getter.receiverParameter?.returnType?.fqNameString == "kotlin.Lazy"
    return delegate.takeIf { factory?.fqNameString == "kotlin.lazy" && isStandardGetter }
}

// The enclosing expression for the same call, through wrappers and package qualifiers.
internal fun KtExpression.outerValueWrapper(): KtExpression? = when (val enclosing = parent) {
    is KtQualifiedExpression -> enclosing.takeIf { it.selectorExpression == this }
    is KtParenthesizedExpression -> enclosing
    is KtLabeledExpression -> enclosing
    is KtAnnotatedExpression -> enclosing
    else -> null
}

internal fun KtExpression.valueCall(): KtCallExpression? = when (val expression = KtPsiUtil.deparenthesize(this)) {
    is KtCallExpression -> expression
    is KtQualifiedExpression -> expression.selectorExpression as? KtCallExpression
    else -> null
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

private val SCOPE_FUNCTION_FQ_NAMES = setOf("kotlin.let", "kotlin.run")

private val RESULT_FORWARDING_FQ_NAMES = SCOPE_FUNCTION_FQ_NAMES + setOf(
    // Standard library.
    "kotlin.with",
    "kotlin.synchronized",
    "kotlin.use",
    "kotlin.io.use",
    "kotlin.io.useLines",
    "kotlin.io.path.useLines",
    "kotlin.collections.ifEmpty",
    "kotlin.collections.getOrPut",
    "kotlin.collections.getOrElse",
    "kotlin.collections.elementAtOrElse",
    "kotlin.collections.fold",
    "kotlin.collections.foldIndexed",
    "kotlin.collections.foldRight",
    "kotlin.collections.foldRightIndexed",
    "kotlin.collections.reduce",
    "kotlin.collections.reduceIndexed",
    "kotlin.collections.reduceOrNull",
    "kotlin.collections.reduceIndexedOrNull",
    "kotlin.collections.reduceRight",
    "kotlin.collections.reduceRightIndexed",
    "kotlin.collections.reduceRightOrNull",
    "kotlin.collections.reduceRightIndexedOrNull",
    "kotlin.sequences.elementAtOrElse",
    "kotlin.sequences.fold",
    "kotlin.sequences.foldIndexed",
    "kotlin.sequences.reduce",
    "kotlin.sequences.reduceIndexed",
    "kotlin.sequences.reduceOrNull",
    "kotlin.sequences.reduceIndexedOrNull",
    "kotlin.text.ifEmpty",
    "kotlin.text.ifBlank",
    "kotlin.text.fold",
    "kotlin.text.foldIndexed",
    "kotlin.text.foldRight",
    "kotlin.text.foldRightIndexed",
    "kotlin.concurrent.withLock",
    "kotlin.concurrent.read",
    "kotlin.concurrent.write",
    "kotlin.concurrent.getOrSet",
    "kotlin.getOrElse",
    "kotlin.fold",
    // kotlinx.coroutines.
    "kotlinx.coroutines.withContext",
    "kotlinx.coroutines.coroutineScope",
    "kotlinx.coroutines.supervisorScope",
    "kotlinx.coroutines.withTimeout",
    "kotlinx.coroutines.withTimeoutOrNull",
    "kotlinx.coroutines.runBlocking",
    "kotlinx.coroutines.runInterruptible",
    "kotlinx.coroutines.sync.withLock",
    "kotlinx.coroutines.sync.withPermit",
)

private val RECEIVER_SHARING_FQ_NAMES = setOf(
    // Calls that return their receiver.
    "kotlin.apply",
    "kotlin.also",
    "kotlin.takeIf",
    "kotlin.takeUnless",
    "kotlin.collections.ifEmpty",
    "kotlin.collections.onEach",
    "kotlin.collections.onEachIndexed",
    // Views backed by their receiver.
    "kotlin.collections.MutableMap.keys",
    "kotlin.collections.MutableMap.values",
    "kotlin.collections.MutableMap.entries",
    "kotlin.collections.MutableIterable.iterator",
    "kotlin.collections.MutableList.listIterator",
    "kotlin.collections.MutableList.subList",
    "kotlin.collections.asReversed",
    "kotlin.collections.withDefault",
)
