package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

// Resolves a call once when both its target function and its parameter-bound arguments are needed.
internal fun KaSession.resolvedFunctionCall(call: KtCallElement): KaFunctionCall<*>? =
    call.resolveToCall()?.successfulFunctionCallOrNull()

// The arguments of a resolved call, each with the name of the parameter it is bound to, so that a named or reordered
// argument is read as what it stands for.
internal fun KaFunctionCall<*>.argumentsByParameter(): List<Pair<String, KtExpression>> =
    valueArgumentMapping.map { (argument, parameter) -> parameter.symbol.name.asString() to argument }

// The argument bound to `parameter` in a resolved call, if present.
internal fun KaFunctionCall<*>.argumentFor(parameter: String): KtExpression? =
    valueArgumentMapping.entries.firstOrNull { (_, bound) -> bound.symbol.name.asString() == parameter }?.key

// The value that a Kotlin scope function runs this lambda on: `context` in `with(context) { }`,
// `context.apply { }` and `context.let { }`.
internal fun KaSession.scopeSubject(function: PsiElement?): KtExpression? {
    val lambda = (function as? KtFunctionLiteral)?.parent as? KtLambdaExpression
    val call = lambda?.argumentCall()?.first
    val resolved = call?.let { resolvedFunctionCall(it) }
    return when (resolved?.run { symbol.fqNameString }) {
        "kotlin.with" -> resolved.argumentFor("receiver")?.takeIf { it != lambda }
        in SCOPE_EXTENSIONS -> call?.getQualifiedExpressionForSelector()?.receiverExpression
        else -> null
    }
}

// Inside such a lambda, `this` or the lambda's parameter is the value that the scope function was called on.
internal fun KaSession.scopeValue(expression: KtExpression): KtExpression? {
    val owner = when (expression) {
        is KtThisExpression -> thisReceiverOwner(expression)
        is KtNameReferenceExpression -> (resolvedVariable(expression) as? KaValueParameterSymbol)?.containingDeclaration
        else -> null
    }
    return scopeSubject(owner?.psi)
}

private val SCOPE_EXTENSIONS = setOf("kotlin.run", "kotlin.apply", "kotlin.let", "kotlin.also")
