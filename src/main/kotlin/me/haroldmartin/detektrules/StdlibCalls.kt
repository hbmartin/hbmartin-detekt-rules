package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtElement

// detekt 2's `analyze` provides the session as a context parameter, while these helpers are `KaSession` extensions.
// This hands that session to a block as its receiver.
internal inline fun <R> analyzeWithSession(element: KtElement, crossinline action: KaSession.() -> R): R =
    analyze(element) { sessionReceiver(action) }

@PublishedApi
context(session: KaSession)
internal inline fun <R> sessionReceiver(action: KaSession.() -> R): R = session.action()

// The function a call resolves to, including calls on implicit receivers, e.g. `with(list) { first() }`.
internal fun KaSession.resolvedFunction(call: KtCallExpression): KaFunctionSymbol? =
    call.resolveToCall()?.successfulFunctionCallOrNull()?.symbol

// The function a bound (`list::first`) or unbound (`List<Int>::first`) callable reference resolves to.
@OptIn(KaExperimentalApi::class)
internal fun KaSession.resolvedCallable(reference: KtCallableReferenceExpression): KaCallableSymbol? =
    reference.resolveSymbol()

// The declared receiver of the resolved callable: its extension receiver, or the class it is a member of. Using
// the declaration rather than the receiver value handles explicit, implicit, safe-call, smart-cast, and callable
// reference receivers alike.
internal fun KaSession.declaredReceiverType(callable: KaCallableSymbol): KaType? =
    callable.receiverParameter?.returnType ?: (callable.containingDeclaration as? KaClassSymbol)?.defaultType

// Uses the containing package rather than the FqName parent so members, e.g. `ArrayDeque.first()`, match too.
internal fun KaCallableSymbol.isInPackage(packages: Set<String>): Boolean =
    callableId?.run { packageName.asString() } in packages

// Matches a function or property by its own FqName or that of any declaration it overrides, e.g. the
// `MutableList.iterator()` override matches `kotlin.collections.MutableIterable.iterator`.
internal fun KaSession.matchesOrOverrides(callable: KaCallableSymbol, fqNames: Set<String>): Boolean =
    (sequenceOf(callable) + callable.allOverriddenSymbols).any { it.fqNameString in fqNames }

internal val KaCallableSymbol.fqNameString: String?
    get() = callableId?.run { asSingleFqName().asString() }

internal fun KaSession.isOrExtendsAnyOf(type: KaType, fqNames: Set<String>): Boolean =
    type.fqNameString in fqNames || type.allSupertypes.any { it.fqNameString in fqNames }

internal val KaType.fqNameString: String?
    get() = when (this) {
        is KaFlexibleType -> lowerBound.fqNameString
        is KaDefinitelyNotNullType -> original.fqNameString
        is KaClassType -> classId.asSingleFqName().asString()
        else -> null
    }

internal val KtCallExpression.argumentsHint: String
    get() = when {
        lambdaArguments.isNotEmpty() -> " { ... }"
        valueArguments.isEmpty() -> "()"
        else -> "(...)"
    }
