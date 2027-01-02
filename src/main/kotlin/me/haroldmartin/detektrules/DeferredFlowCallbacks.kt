package me.haroldmartin.detektrules

import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

// A direct return of flow { } defers the callback if all references to it are inside the builder.
// Include default expressions in that proof. An inherited default may run outside the visible declaration.
internal fun KaSession.defersCallbackIntoFlow(call: KaFunctionCall<*>, parameter: KaValueParameterSymbol): Boolean {
    val callee = call.symbol
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val source = declared?.psi as? KtNamedFunction
    val original = declared?.run { valueParameters.getOrNull(callee.valueParameters.indexOf(parameter)) }
    if (declared == null || source == null || original == null) return false
    val block = source.takeIf { hasFixedDispatch(call) && !hasPossibleInheritedDefault(call, declared) }
        ?.let { returnedFlowBlock(it) }
    return block != null && source.collectDescendantsOfType<KtNameReferenceExpression> {
        it.getReferencedName() == original.name.asString() && namedVariable(it) == original
    }.all { PsiTreeUtil.isAncestor(block, it, true) }
}

private fun KaSession.returnedFlowBlock(source: KtNamedFunction): KtFunction? {
    val body = source.bodyExpression
    val result = if (body is KtBlockExpression) {
        (body.statements.singleOrNull() as? KtReturnExpression)?.returnedExpression
    } else {
        body
    }
    val builder = result?.valueCall()?.takeIf { resolvedFunction(it)?.fqNameString == COLD_FLOW_BUILDER }
    return builder?.valueArguments?.singleOrNull()?.functionValue()
}

private fun KaSession.hasPossibleInheritedDefault(call: KaFunctionCall<*>, declared: KaNamedFunctionSymbol): Boolean {
    if (declared.allOverriddenSymbols.none()) return false
    val supplied = call.valueArgumentMapping.values.map { it.symbol }.toSet()
    return call.symbol.valueParameters.any { it !in supplied }
}
