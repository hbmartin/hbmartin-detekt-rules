package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaJavaFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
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

// The receiver template for a callable reference: inner-class constructors take their enclosing class, while
// non-inner constructors and static Java members take no receiver at all.
internal fun KaSession.callableReceiverTemplate(callable: KaCallableSymbol): KaType? = when {
    callable is KaConstructorSymbol -> {
        (callable.containingDeclaration as? KaNamedClassSymbol)
            ?.takeIf { it.isInner }
            ?.let { (it.containingDeclaration as? KaClassSymbol)?.defaultType }
    }

    callable.isStaticMember -> {
        null
    }

    else -> {
        declaredReceiverType(callable)
    }
}

private val KaCallableSymbol.isStaticMember: Boolean
    get() = (this as? KaNamedFunctionSymbol)?.isStatic == true ||
        (this as? KaPropertySymbol)?.isStatic == true ||
        (this as? KaJavaFieldSymbol)?.isStatic == true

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
    (type as? KaIntersectionType)?.run { conjuncts.any { isOrExtendsAnyOf(it, fqNames) } }
        ?: (type.fqNameString in fqNames || type.allSupertypes.any { it.fqNameString in fqNames })

internal val JAVA_ORIGINS = setOf(KaSymbolOrigin.JAVA_SOURCE, KaSymbolOrigin.JAVA_LIBRARY)

// `Iterable.iterator()` with no Kotlin override. A Java type that doesn't redeclare it inherits the member that
// Kotlin maps it to.
internal fun KaSession.isJavaIterator(callable: KaCallableSymbol): Boolean {
    val original = callable.fakeOverrideOriginal
    val isFromJava = original.origin in JAVA_ORIGINS || original.fqNameString in ITERATOR_FUNCTION_FQ_NAMES
    return isFromJava && matchesOrOverrides(callable, ITERATOR_FUNCTION_FQ_NAMES)
}

private val ITERATOR_FUNCTION_FQ_NAMES = setOf("kotlin.collections.MutableIterable.iterator")

private val JAVA_ITERATION_VIEWS = setOf("kotlin.collections.MutableIterable", "kotlin.collections.MutableIterator")

// The supertypes that say something about mutability. Java has one `Iterable` and one `Iterator`, which Kotlin reads
// as `MutableIterable` and `MutableIterator` supertypes of every Java class implementing them, e.g.
// `java.nio.file.Path`. Those two count only when a Kotlin declaration names them as a direct supertype.
internal fun KaSession.mutabilitySupertypes(type: KaType): Sequence<KaType> {
    val subtypes by lazy(LazyThreadSafetyMode.NONE) { (sequenceOf(type) + type.allSupertypes).toList() }
    return type.allSupertypes.filter { supertype ->
        val name = supertype.fqNameString
        name !in JAVA_ITERATION_VIEWS || subtypes.any { subtype ->
            val unwrapped = subtype.unwrap()
            val origin = (unwrapped as? KaTypeParameterType)?.run { symbol.origin } ?: unwrapped.expandedSymbol?.origin
            origin !in JAVA_ORIGINS && subtype.directSupertypes.any { direct ->
                val isUpperMatched = direct !is KaFlexibleType || direct.upperBound.fqNameString == name
                direct.fqNameString == name && isUpperMatched
            }
        }
    }
}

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
