package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtConstructorDelegationCall
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtSuperTypeListEntry
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

// `class Shown { val length = query.length }` reads `query` when a `Shown` is made, not where the class is declared.
// That happens through a direct constructor call (`Shown()`), a subclass or anonymous object (`object : Shown() {}`,
// `class Sub : Shown()`), or a constructor reference passed to an in-place call (`items.map(::Shown)`).
internal fun KaSession.isMadeByCalculation(
    made: KtClass,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val name = made.name ?: return false
    val hasDirectCall = block.collectDescendantsOfType<KtCallExpression> { it.calledConstructorName == name }
        .any { call ->
            val callee = resolvedFunctionCall(call)?.symbol as? KaConstructorSymbol
            callee?.returnType?.expandedSymbol?.psi == made && runsWithCalculation(call, block, visited)
        }
    val hasSupertype = !hasDirectCall && block.collectDescendantsOfType<KtSuperTypeListEntry> {
        (it.typeReference?.typeElement as? KtUserType)?.referencedName == name
    }.any { entry ->
        entry.typeReference?.type?.expandedSymbol?.psi == made && runsWithCalculation(entry, block, visited)
    }
    return hasDirectCall || hasSupertype || block.collectDescendantsOfType<KtCallableReferenceExpression> {
        it.callableReference.getReferencedName() == name
    }.any { ref ->
        val callee = resolvedCallable(ref) as? KaConstructorSymbol
        callee?.returnType?.expandedSymbol?.psi == made && isCalledInPlace(ref) &&
            runsWithCalculation(ref, block, visited)
    }
}

// A secondary constructor runs when a call, supertype entry, delegation call (`this(...)`/`super(...)`), or in-place
// constructor reference invokes it. A constructor parameter's default value runs only when such a call omits it.
internal fun KaSession.isConstructorRun(
    target: PsiElement,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val defaultParameter = target as? KtParameter
    val constructor = (defaultParameter?.parent?.parent ?: target) as? KtConstructor<*>
    val name = (constructor?.getContainingClassOrObject() as? KtClass)?.name ?: return false
    val hasCall = block.collectDescendantsOfType<KtCallElement> {
        it is KtConstructorDelegationCall || it.calledConstructorName == name
    }.any { call ->
        val resolved = resolvedFunctionCall(call)
        val callee = resolved?.symbol as? KaConstructorSymbol
        callee?.run { fakeOverrideOriginal.psi } == constructor &&
            omitsDefaultArgument(resolved, defaultParameter) &&
            runsWithCalculation(call, block, visited)
    }
    return hasCall || block.collectDescendantsOfType<KtCallableReferenceExpression> {
        it.callableReference.getReferencedName() == name
    }.any { ref ->
        val callee = resolvedCallable(ref) as? KaConstructorSymbol
        val isMatching = callee?.run { fakeOverrideOriginal.psi } == constructor &&
            (defaultParameter == null || omitsDefault(ref, defaultParameter))
        isMatching && isCalledInPlace(ref) && runsWithCalculation(ref, block, visited)
    }
}

private fun omitsDefaultArgument(resolved: KaFunctionCall<*>?, defaultParameter: KtParameter?): Boolean =
    defaultParameter == null || resolved?.run { valueArgumentMapping.values }.orEmpty().none { bound ->
        bound.symbol.psi == defaultParameter || bound.symbol.name.asString() == defaultParameter.name
    }

private val KtCallElement.calledConstructorName: String?
    get() = when (this) {
        is KtCallExpression -> (calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        is KtSuperTypeCallEntry -> (typeReference?.typeElement as? KtUserType)?.referencedName
        else -> null
    }

// Callable reference adaptation binds positional prefix arguments, so a trailing parameter's default runs when the
// adapted function type accepts at most `index` arguments (excluding the implicit outer receiver of an unbound inner
// class constructor reference).
@OptIn(KaExperimentalApi::class)
private fun KaSession.omitsDefault(reference: KtCallableReferenceExpression, parameter: KtParameter): Boolean {
    val constructor = parameter.parent?.parent as? KtConstructor<*>
    val owner = constructor?.getContainingClassOrObject() as? KtClass
    val arity = (reference.expressionType as? KaFunctionType)?.run { parameterTypes.size }
    val isUnboundInner = owner?.isInner() == true && reference.resolveCall()?.dispatchReceiver == null
    val passed = arity?.let { if (isUnboundInner) it - 1 else it }
    return constructor != null && passed != null && passed <= constructor.valueParameters.indexOf(parameter)
}
