package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression

// The arguments of a call, each with the name of the parameter it is bound to, so that a named or reordered
// argument is read as what it stands for. Empty when the call does not resolve.
internal fun KaSession.argumentsByParameter(call: KtCallExpression): List<Pair<String, KtExpression>> =
    call.resolveToCall()?.successfulFunctionCallOrNull()?.valueArgumentMapping.orEmpty()
        .map { (argument, parameter) -> parameter.symbol.name.asString() to argument }
