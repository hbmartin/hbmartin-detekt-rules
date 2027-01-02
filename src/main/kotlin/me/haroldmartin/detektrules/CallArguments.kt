package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtCallExpression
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

// Effective defaults include those declared on overridden functions.
internal fun KaFunctionCall<*>.omitsDefaultArgument(): Boolean = symbol.valueParameters.any { parameter ->
    parameter.hasDefaultValue && valueArgumentMapping.values.none { it.symbol == parameter }
}

internal data class ScopeSubject(val expression: KtExpression? = null, val implicitOwner: PsiElement? = null)

// Follow nested scope calls on an implicit receiver until there is a written value or an ordinary receiver owner.
internal fun KaSession.scopeSubject(function: PsiElement?, depth: Int = MAX_SCOPE_DEPTH): ScopeSubject? {
    val lambda = (function as? KtFunctionLiteral)?.parent as? KtLambdaExpression
    val call = lambda?.takeIf { depth > 0 }?.argumentCall()?.first ?: return null
    val resolved = resolvedFunctionCall(call)
    return when (resolved?.run { symbol.fqNameString }) {
        "kotlin.with" -> resolved.argumentFor("receiver")?.let { ScopeSubject(expression = it) }
        in SCOPE_EXTENSIONS -> scopeExtensionSubject(call, depth)
        else -> null
    }
}

private fun KaSession.scopeExtensionSubject(call: KtCallExpression, depth: Int): ScopeSubject? =
    call.getQualifiedExpressionForSelector()?.let { ScopeSubject(expression = it.receiverExpression) }
        ?: implicitReceiverOf(call)?.psi?.let { owner ->
            scopeSubject(owner, depth - 1) ?: ScopeSubject(implicitOwner = owner)
        }

// Inside such a lambda, `this` or the lambda's parameter is the value that the scope function was called on.
internal fun KaSession.scopeValue(expression: KtExpression): KtExpression? {
    val owner = when (expression) {
        is KtThisExpression -> thisReceiverOwner(expression)
        is KtNameReferenceExpression -> (resolvedVariable(expression) as? KaValueParameterSymbol)?.containingDeclaration
        else -> null
    }
    return scopeSubject(owner?.psi)?.expression
}

private const val MAX_SCOPE_DEPTH = 8
private val SCOPE_EXTENSIONS = setOf("kotlin.run", "kotlin.apply", "kotlin.let", "kotlin.also")
