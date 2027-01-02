package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaExplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

// Check direct calls at the top level of the helper, including val result = block() followed by a return.
// A second reference could save or forward the callback to code that runs later.
internal fun KaSession.directlyInvokesParameter(
    call: KaFunctionCall<*>,
    parameter: KaValueParameterSymbol,
    allowOpenHelper: Boolean,
): Boolean {
    val callee = call.symbol
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val source = declared?.psi as? KtNamedFunction
    val body = source?.bodyExpression ?: return false
    val original = declared.valueParameters.getOrNull(callee.valueParameters.indexOf(parameter))
    return original != null && (allowOpenHelper || hasFixedDispatch(call)) &&
        invokesOnlyDirectly(body, original)
}

// A collection must stay unshared even if a virtual call could dispatch to another implementation. An enum class is
// final, but one of its entries can override a member that it leaves open.
internal fun KaSession.hasFixedDispatch(call: KaFunctionCall<*>): Boolean {
    val receiver = call.dispatchReceiver
    val written = (receiver as? KaExplicitReceiverValue)?.expression
    val construction = written?.valueCall()?.let { resolvedFunctionCall(it) }?.symbol
    val owner = receiver?.run { type.expandedSymbol }
    val isOverridable = owner?.classKind == KaClassKind.ENUM_CLASS && !isEntryWithoutBody(written)
    val isFinalOwner = owner?.modality == KaSymbolModality.FINAL && !isOverridable
    val isExactReceiver = isFinalOwner || written is KtSuperExpression || construction is KaConstructorSymbol
    return (call.symbol.modality == KaSymbolModality.FINAL || isExactReceiver) && !runsInDelegate(call)
}

// `Mode.LAZY` names its entry, and an entry without a body runs what the enum class declares.
private fun KaSession.isEntryWithoutBody(receiver: KtExpression?): Boolean {
    val written = receiver?.let { KtPsiUtil.safeDeparenthesize(it) }
    val name = (written as? KtQualifiedExpression)?.selectorExpression ?: written
    val entry = (name as? KtNameReferenceExpression)?.let { namedVariable(it) } as? KaEnumEntrySymbol
    val declaration = entry?.psi as? KtEnumEntry
    return declaration != null && declaration.body == null
}

// A member that a class delegates runs in the delegate, whatever the declaration it stands for does. A subclass
// inherits the delegation, and sees the member as a substituted copy when the delegating class has type arguments.
private fun KaSession.runsInDelegate(call: KaFunctionCall<*>): Boolean {
    val callee = call.symbol
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val receiver = call.dispatchReceiver?.type
    val owners = (sequenceOf(receiver) + receiver?.allSupertypes.orEmpty()).mapNotNull { it?.expandedSymbol }
    val isInherited = declared != null && owners.any { owner ->
        owner.delegatedMemberScope.callables(declared.name).any { it.fakeOverrideOriginal == declared }
    }
    return callee.origin == KaSymbolOrigin.DELEGATED || isInherited
}

private fun KaSession.invokesOnlyDirectly(body: KtExpression, parameter: KaValueParameterSymbol): Boolean {
    val statements = (body as? KtBlockExpression)?.statements ?: listOf(body)
    val names = body.collectDescendantsOfType<KtNameReferenceExpression> {
        it.getReferencedName() == parameter.name.asString() && namedVariable(it) == parameter
    }
    val use = names.singleOrNull() ?: return false
    return statements.any { statement ->
        val expression = when (statement) {
            is KtReturnExpression -> statement.returnedExpression
            is KtProperty -> statement.initializer
            else -> statement
        }
        val call = expression?.valueCall()?.let { resolvedFunctionCall(it) }
        val receiver = (call?.dispatchReceiver as? KaExplicitReceiverValue)?.expression
        receiver != null && KtPsiUtil.safeDeparenthesize(receiver) == use && callsSuppliedOperation(call, parameter)
    }
}

private fun KaSession.callsSuppliedOperation(call: KaFunctionCall<*>?, parameter: KaValueParameterSymbol): Boolean {
    val called = call?.run { symbol.fakeOverrideOriginal as? KaNamedFunctionSymbol } ?: return false
    val owner = called.containingDeclaration as? KaClassSymbol
    val classId = owner?.classId
    val packageName = classId?.run { packageFqName.asString() }
    val name = classId?.run { shortClassName.asString() }.orEmpty()
    val isFunctionInvoke = called.name.asString() == "invoke" && when (packageName) {
        "kotlin" -> name.startsWith("Function")
        "kotlin.coroutines" -> name.startsWith("SuspendFunction")
        else -> false
    }
    val type = parameter.returnType.fullyExpandedType
    val isSamMethod = called.modality == KaSymbolModality.ABSTRACT && type.isFunctionalInterface &&
        abstractCallbackOf(type.expandedSymbol) == called
    return !called.isExtension && (isFunctionInvoke || isSamMethod)
}

private fun KaSession.abstractCallbackOf(owner: KaClassSymbol?): KaNamedFunctionSymbol? = owner?.run {
    memberScope.callables.filterIsInstance<KaNamedFunctionSymbol>()
        .singleOrNull { it.modality == KaSymbolModality.ABSTRACT }
        ?.fakeOverrideOriginal as? KaNamedFunctionSymbol
}
