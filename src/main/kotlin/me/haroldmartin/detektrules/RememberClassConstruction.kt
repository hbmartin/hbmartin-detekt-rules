package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtConstructorDelegationCall
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtSuperTypeListEntry
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

// `class Shown { val length = query.length }` reads `query` when a `Shown` is made, not where the class is declared.
// That happens through a direct constructor call (`Shown()`), a subclass or anonymous object (`object : Shown() {}`,
// `class Sub : Shown()`), or a constructor reference that the calculation calls (`items.map(::Shown)`).
internal fun KaSession.isMadeByCalculation(
    made: KtClass,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val name = made.name ?: return false
    val calls = block.collectDescendantsOfType<KtCallExpression> { it.calledConstructorName == name }
    val hasDirectCall = calls.any { call ->
        val callee = resolvedFunctionCall(call)?.symbol as? KaConstructorSymbol
        callee?.containingDeclaration?.psi == made && runsWithCalculation(call, block, visited)
    }
    val supertypes = block.collectDescendantsOfType<KtSuperTypeListEntry> {
        (it.typeReference?.typeElement as? KtUserType)?.referencedName == name
    }
    val hasSupertype = supertypes.any { entry ->
        entry.typeReference?.type?.expandedSymbol?.psi == made && runsWithCalculation(entry, block, visited)
    }
    val references = block.collectDescendantsOfType<KtCallableReferenceExpression> {
        it.callableReference.getReferencedName() == name
    }
    val hasReference = references.any { ref ->
        val callee = resolvedCallable(ref) as? KaConstructorSymbol
        callee?.containingDeclaration?.psi == made && isCalledByCalculation(ref, block, visited)
    }
    return hasDirectCall || hasSupertype || hasReference
}

// A secondary constructor runs when a call, supertype entry, delegation call (`this(...)`/`super(...)`), or called
// constructor reference invokes it. A constructor parameter's default value runs only when such a call omits it.
internal fun KaSession.isConstructorRun(
    target: PsiElement,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val defaultParameter = target as? KtParameter
    val constructor = (defaultParameter?.parent?.parent ?: target) as? KtConstructor<*>
    val name = (constructor?.getContainingClassOrObject() as? KtClass)?.name ?: return false
    val calls = block.collectDescendantsOfType<KtCallElement> {
        it is KtConstructorDelegationCall || it.calledConstructorName == name
    }
    val hasCall = calls.any { call ->
        val resolved = resolvedFunctionCall(call)
        val callee = resolved?.symbol as? KaConstructorSymbol
        val isTargetUsed = defaultParameter == null ||
            resolved?.valueArgumentMapping.orEmpty().values.none { it.symbol.psi == defaultParameter }
        callee?.run { fakeOverrideOriginal.psi } == constructor && isTargetUsed &&
            runsWithCalculation(call, block, visited)
    }
    val references = block.collectDescendantsOfType<KtCallableReferenceExpression> {
        it.callableReference.getReferencedName() == name
    }
    val hasReference = references.any { ref ->
        val callee = resolvedCallable(ref) as? KaConstructorSymbol
        val isMatching = callee?.run { fakeOverrideOriginal.psi } == constructor &&
            (defaultParameter == null || omitsDefault(ref, defaultParameter))
        isMatching && isCalledByCalculation(ref, block, visited)
    }
    return hasCall || hasReference
}

// A reference such as `::Shown` makes a `Shown` where it is called: where it stands, as in `items.map(::Shown)`, or,
// when a local `val` holds it, where that one is called or passed on, as in `val make = ::Shown` with `make()`.
@Suppress("AvoidMutableCollections")
private fun KaSession.isCalledByCalculation(
    function: KtExpression,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val expanded = mutableSetOf<KtProperty>()
    val pending = ArrayDeque(listOf(function))
    val usesByName by lazy {
        block.collectDescendantsOfType<KtNameReferenceExpression>().groupBy { it.getReferencedName() }
    }
    while (pending.isNotEmpty()) {
        val use = pending.removeFirst()
        val result = use.outermostResult
        val isCalled = mayCallInPlace(result)
        if (isCalled && runsWithCalculation(use, block, visited)) return true
        val holder = (result.parent as? KtProperty)?.takeIf { it.isLocal && !it.isVar && expanded.add(it) }
        if (holder != null) {
            usesByName[holder.name].orEmpty().filterTo(pending) { namedVariable(it)?.psi == holder }
        }
    }
    return false
}

private val KtCallElement.calledConstructorName: String?
    get() = when (this) {
        is KtCallExpression -> (calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        is KtSuperTypeCallEntry -> (typeReference?.typeElement as? KtUserType)?.referencedName
        else -> null
    }

// Callable reference adaptation binds positional prefix arguments, so a trailing parameter's default runs when the
// adapted function type accepts at most `index` arguments (excluding the implicit outer receiver of an unbound inner
// class constructor reference). A `vararg` before the parameter also takes the arguments after its own that have the
// same type, so the default runs then too. From the first one of another type on, each goes to the parameter at its
// position, as the `Int` in `(String, Int) -> Shown` does, and so does each after a `vararg` passed as one array.
@OptIn(KaExperimentalApi::class)
private fun KaSession.omitsDefault(reference: KtCallableReferenceExpression, parameter: KtParameter): Boolean {
    val constructor = parameter.parent?.parent as? KtConstructor<*>
    val owner = constructor?.getContainingClassOrObject() as? KtClass
    val isUnboundInner = owner?.isInner() == true && reference.resolveCall()?.dispatchReceiver == null
    val receivers = if (isUnboundInner) 1 else 0
    // Adaptation uses the expected types, which can be narrower than the reference's substituted parameter types.
    val type = reference.expectedType?.fullyExpandedType as? KaFunctionType
        ?: reference.expressionType as? KaFunctionType
    val passed = type?.run { (listOfNotNull(receiverType) + parameterTypes).drop(receivers) }
    val index = constructor?.valueParameters.orEmpty().indexOf(parameter)
    val vararg = constructor?.valueParameters.orEmpty().indexOfFirst { it.isVarArg }
    val spread = passed?.takeIf { vararg in 0 until index && index < it.size }?.slice(vararg..index).orEmpty()
    val element = spread.firstOrNull()?.takeIf { it.fqNameString !in ARRAY_FQ_NAMES }
    val isTakenByVararg = element != null && spread.all { it.semanticallyEquals(element) }
    return passed != null && (passed.size <= index || isTakenByVararg)
}
