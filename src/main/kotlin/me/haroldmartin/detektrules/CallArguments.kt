package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtExpression

// Resolves a call once when both its target function and its parameter-bound arguments are needed. The call can be
// the `Base()` in the supertypes of a class or an object.
internal fun KaSession.resolvedFunctionCall(call: KtCallElement): KaFunctionCall<*>? =
    call.resolveToCall()?.successfulFunctionCallOrNull()

// The arguments of a resolved call, each with the name of the parameter it is bound to, so that a named or reordered
// argument is read as what it stands for.
internal fun KaFunctionCall<*>.argumentsByParameter(): List<Pair<String, KtExpression>> =
    valueArgumentMapping.map { (argument, parameter) -> parameter.symbol.name.asString() to argument }

// The argument bound to `parameter` in a resolved call, if present.
internal fun KaFunctionCall<*>.argumentFor(parameter: String): KtExpression? =
    valueArgumentMapping.entries.firstOrNull { (_, bound) -> bound.symbol.name.asString() == parameter }?.key
