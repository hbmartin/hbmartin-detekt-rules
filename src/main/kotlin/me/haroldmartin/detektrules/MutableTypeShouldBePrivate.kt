package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaScriptSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Reports properties, `val`/`var` constructor parameters, and functions that are visible outside
 * their file or class (public, protected, or internal) whose declared or inferred type or return type
 * is a `Mutable*` type, e.g. `MutableStateFlow` or `MutableList`, or a subtype of one, e.g.
 * `ArrayList`. Java classes that are only `Iterable` or `Iterator`, such as `java.nio.file.Path`, are
 * not reported. Mutation by consumers can lead to unexpected behavior, so prefer exposing a read-only
 * type instead, e.g. with `_mutableStateFlow.asStateFlow()`. An override is reported when it exposes
 * mutability that is not already covered by an inherited declaration. Local declarations, private
 * declarations, and members of private or local classes are exempt, and so is a function that returns
 * one of its own type parameters, such as `fun <C : MutableCollection<T>> copyTo(destination: C): C`,
 * since its caller chooses that type. Types matching a regex in `allowedTypes` are permitted,
 * including import aliases in explicit type annotations and type parameters whose mutable upper
 * bounds are all allowed.
 *
 * An `expect` class counts as mutable when its `actual` class or typealias is, whichever of their
 * files detekt reads first. An `expect` declaration and its `actual` one are reported once. It is the
 * `expect` declaration when its type is mutable in common code, since the `actual` one has to match
 * it. It is the `actual` one, on each platform, when only an `actual` class or typealias makes the
 * type mutable (directly, through a typealias, as a supertype, or as a type-parameter bound), since
 * `expect class Bag` does not show that `actual class Bag` is a `MutableList`. When one detekt run
 * covers the sources of several platforms, a class that is mutable on one of them can count as
 * mutable on all.
 *
 * <noncompliant>
 * val state = MutableStateFlow(0)
 * class Cart(val items: MutableList<Item>)
 * fun pending(): MutableList<Item> = queue
 * </noncompliant>
 *
 * <compliant>
 * private val _state = MutableStateFlow(0)
 * val state = _state.asStateFlow()
 * class Cart(val items: List<Item>)
 * fun pending(): List<Item> = queue
 * </compliant>
 */
class MutableTypeShouldBePrivate(config: Config) :
    Rule(
        config,
        "Do not expose Mutable* types, e.g. MutableStateFlow, from public properties and functions",
    ),
    RequiresAnalysisApi {
    @Configuration(
        "regexes of types that are allowed to be exposed, matched against the simple or fully qualified name of " +
            "the property's or function's type, its typealias or import alias, or its Mutable* supertype",
    )
    private val allowedTypes: List<Regex> by config(emptyList<String>()) {
        it.map(String::toRegex)
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.isLocal) return
        val isExposedMutable = analyzeWithSession(property) {
            (property.symbol as? KaPropertySymbol)
                ?.takeIf { isUnaccountedMutableExposure(it, property.declaredTypeReference) }
                ?.let { !isLeftToCounterpart(property, it) }
        }
        if (isExposedMutable == true) reportExposedMutable(property)
    }

    override fun visitParameter(parameter: KtParameter) {
        super.visitParameter(parameter)
        if (!parameter.hasValOrVar()) return
        val isExposedMutable = analyzeWithSession(parameter) {
            (parameter.symbol as? KaValueParameterSymbol)?.primaryConstructorProperty
                ?.takeIf { isUnaccountedMutableExposure(it, parameter.typeReference) }
                ?.let { !isLeftToCounterpart(parameter, it) }
        }
        if (isExposedMutable == true) reportExposedMutable(parameter)
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        if (function.isLocal) return
        val isExposedMutable = analyzeWithSession(function) {
            !returnsOwnTypeParameter(function.symbol) &&
                isUnaccountedMutableExposure(function.symbol, function.typeReference) &&
                !isLeftToCounterpart(function, function.symbol)
        }
        if (isExposedMutable) reportMutableResult(function)
    }

    private fun reportExposedMutable(declaration: KtNamedDeclaration) {
        report(
            Finding(
                entity = Entity.from(declaration),
                message = "${declaration.name ?: "Property"} should be private since it is a mutable type.",
            ),
        )
    }

    private fun reportMutableResult(function: KtNamedFunction) {
        report(
            Finding(
                entity = Entity.from(function),
                message = "${function.name ?: "Function"} returns a mutable type. Return a read-only type or " +
                    "make it private.",
            ),
        )
    }

    private fun KaSession.isUnaccountedMutableExposure(
        callable: KaCallableSymbol,
        typeReference: KtTypeReference?,
    ): Boolean = exposesMutableType(callable, typeReference) && !hasMutableAncestor(callable)

    // A substituted type on an override can be mutable even though the declaration it overrides wasn't.
    private fun KaSession.hasMutableAncestor(callable: KaCallableSymbol): Boolean = callable.allOverriddenSymbols
        .map { it.fakeOverrideOriginal }
        .filter { it.origin !in OVERRIDE_ORIGINS }
        .any { exposesMutableType(it, it.sourceTypeReference()) }

    private fun KaSession.exposesMutableType(callable: KaCallableSymbol, typeReference: KtTypeReference?): Boolean {
        val declaredType = callable.returnType.upperBoundIfFlexible()
        return isExposedFromDeclaringType(callable) && isMutable(declaredType) &&
            !isAllowed(declaredType, typeReference) && !hasAllowedExpect(callable)
    }

    // An actual getter can spell the allowed expect type as its backing class. Only an unambiguous signature
    // match can carry an exemption over to the platform declaration.
    private fun KaSession.hasAllowedExpect(callable: KaCallableSymbol): Boolean {
        val declaration = (callable.psi as? KtNamedDeclaration)?.takeIf { it.hasModifier(KtTokens.ACTUAL_KEYWORD) }
        val counterpart = declaration?.takeIf { allowedTypes.isNotEmpty() }
            ?.let { expectsFor(it, allowShapeFallback = false).singleOrNull()?.symbol as? KaCallableSymbol }
        return counterpart != null &&
            isAllowed(counterpart.returnType.upperBoundIfFlexible(), counterpart.sourceTypeReference())
    }

    private fun KaSession.isAllowed(type: KaType, typeReference: KtTypeReference?): Boolean {
        if (allowedTypes.isEmpty()) return false
        val written = typeReference?.typeElement.writtenTypeName()
        val isWrittenAllowed = written != null && allowedTypes.any { it.matches(written) }
        return isWrittenAllowed || isAllowedType(type)
    }

    // The type's own class and typealias always count. The Mutable* supertypes only count when the type itself is a
    // class that isn't Mutable*, so that allowing e.g. `MutableList` also allows `ArrayList`, while allowing
    // `MutableSharedFlow` does not allow `MutableStateFlow` and allowing `MutableCollection` does not allow
    // `T : MutableList<Int>`. A type parameter is allowed when every mutable upper bound is allowed, and an `expect`
    // class when the type that an `actual` typealias gives it is.
    private fun KaSession.isAllowedType(type: KaType, visited: Set<KaDeclarationSymbol> = emptySet()): Boolean {
        val unwrapped = type.fullyExpandedType.unwrap()
        val own = unwrapped.expandedSymbol
        val actualTypes = own?.takeUnless { it in visited }?.let(::allowedActualTypes).orEmpty().toList()
        val isNarrower = own != null && !own.isMutableNamed && actualTypes.isEmpty()
        val supertypes = if (isNarrower) mutableClasses(type) else emptySequence()
        val names = (listOfNotNull(own).asSequence() + aliasTypes(type).map { it.symbol } + supertypes).flatMap {
            listOfNotNull(it.name?.asString(), it.classId?.run { asSingleFqName().asString() })
        }
        val parameter = (unwrapped as? KaTypeParameterType)?.run { symbol.takeUnless { it in visited } }
        val isAllowedByBounds = parameter?.let { param ->
            val mutableBounds = param.upperBounds.map { it.upperBoundIfFlexible() }.filter { isMutable(it) }
            mutableBounds.isNotEmpty() && mutableBounds.all { isAllowedType(it, visited + param) }
        } == true
        return names.any { name -> allowedTypes.any { it.matches(name) } } ||
            isAllowedByBounds ||
            actualTypes.any { isAllowedType(it, visited + listOfNotNull(own)) }
    }
}

// Test an expect type against alias targets and nested classifiers actualized by an enclosing alias.
private fun KaSession.allowedActualTypes(symbol: KaClassLikeSymbol): Sequence<KaType> =
    actualsOf(symbol).mapNotNull { actual ->
        when {
            actual is KaTypeAliasSymbol -> actual.expandedType
            actual is KaClassSymbol && !actual.isActual -> actual.defaultType
            else -> null
        }
    }

// `fun <C : MutableCollection<E>> Flow<E>.toCollection(destination: C): C` returns a type that its caller chooses,
// usually by passing the destination in, so the function has no read-only type to return in its place.
private fun KaSession.returnsOwnTypeParameter(function: KaFunctionSymbol): Boolean =
    (function.returnType.fullyExpandedType.unwrap() as? KaTypeParameterType)?.symbol in function.typeParameters

private val OVERRIDE_ORIGINS = setOf(KaSymbolOrigin.SUBSTITUTION_OVERRIDE, KaSymbolOrigin.INTERSECTION_OVERRIDE)

private val HIDDEN_VISIBILITIES = setOf(
    KaSymbolVisibility.PRIVATE,
    KaSymbolVisibility.LOCAL,
    KaSymbolVisibility.UNKNOWN,
)

// Visible outside its file or class only when it and every declaration containing it are, like K1's effective
// visibility. A script is not a container that hides what it declares.
internal fun KaSession.isExposedFromDeclaringType(symbol: KaDeclarationSymbol): Boolean =
    generateSequence(symbol) { it.containingDeclaration }
        .takeWhile { it !is KaScriptSymbol }
        .none { it.visibility in HIDDEN_VISIBILITIES }

private fun KaCallableSymbol.sourceTypeReference(): KtTypeReference? = when (val declaration = psi) {
    is KtProperty -> declaration.declaredTypeReference
    is KtParameter -> declaration.typeReference
    is KtNamedFunction -> declaration.typeReference
    else -> null
}

// An `actual` declaration has to have the type of its `expect` declaration, which is checked where it is written.
// What an `actual` class or typealias is on its own platform does not show there, though: `expect class Bag` says
// nothing of `actual class Bag : MutableList<Int>`. When that is what makes the type mutable, the `actual` declaration
// is the one to report, on each platform. Both sides judge by the type of the `expect` declaration, since the `actual`
// one can write it differently, as `ArrayList<Int>` for `actual typealias Bag = ArrayList<Int>`.
private fun KaSession.isLeftToCounterpart(declaration: KtNamedDeclaration, callable: KaCallableSymbol): Boolean = when {
    declaration.hasModifier(KtTokens.ACTUAL_KEYWORD) -> {
        val expects = expectsFor(declaration).map { it.symbol }.filterIsInstance<KaCallableSymbol>()
        expects.ifEmpty { sequenceOf(callable) }.all { isMutableInCommon(it.returnType) }
    }

    declaration.isExpected -> {
        !isMutableInCommon(callable.returnType) && actualsFor(declaration).any()
    }

    else -> {
        false
    }
}

// Whether the type is mutable by what the common code shows of it. An `actual` class or typealias counts there as its
// `expect` class, whether the type is written with it, extends it, or is bounded by it. Another way to a `Mutable*`
// type still counts, as for `class ListStore : Base(), MutableList<Int>` next to an `actual abstract class Base`. The
// supertypes of a Java class are not in the common code and hold no `actual` class.
private fun KaSession.isMutableInCommon(type: KaType, visited: Set<KaSymbol> = emptySet()): Boolean {
    val written = type.upperBoundIfFlexible()
    val unwrapped = written.unwrap()
    val own = unwrapped.expandedSymbol
    val actual = actualBehind(written)
    val shown = if (actual == null) listOfNotNull(own) else expectsOf(actual).toList()
    val supertypes = if (actual == null) unwrapped.directSupertypes.toList() else shown.flatMap { it.writtenTypes }
    val step = actual ?: own ?: (unwrapped as? KaTypeParameterType)?.symbol
    return when {
        step == null || step in visited -> false
        actual == null && own?.origin in JAVA_ORIGINS -> isMutable(written)
        else -> shown.any { it.isMutableNamed } || supertypes.any { isMutableInCommon(it, visited + step) }
    }
}

internal val KtProperty.declaredTypeReference: KtTypeReference?
    get() = typeReference ?: getter?.typeReference

private tailrec fun KtTypeElement?.writtenTypeName(): String? = when (this) {
    is KtNullableType -> innerType.writtenTypeName()
    is KtUserType -> referencedName
    else -> null
}

private val KaClassLikeSymbol.isMutableNamed: Boolean
    get() = this is KaClassSymbol && name?.run { asString().startsWith("Mutable") } == true

// The Mutable* classes that the type is or extends, also where only the `actual` class or typealias behind an `expect`
// class does. If the sources of several platforms are analyzed together, one of them is enough, since nothing in the
// module tells which platform a file belongs to.
private fun KaSession.mutableClasses(
    type: KaType,
    visited: Set<KaClassLikeSymbol> = emptySet(),
): Sequence<KaClassLikeSymbol> {
    val classes = sequenceOf(type.expandedSymbol) +
        mutabilitySupertypes(type).map { it.lowerBoundIfFlexible().expandedSymbol }
    val expects = (sequenceOf(type) + type.allSupertypes).mapNotNull { it.unwrap().expandedSymbol }
        .filter { it.isExpect && it !in visited }
    val onPlatforms = expects.flatMap { expect ->
        actualsOf(expect).flatMap { it.writtenTypes }.flatMap { mutableClasses(it, visited + expect) }
    }
    return classes.filterNotNull().filter { it.isMutableNamed } + onPlatforms
}

private fun KaSession.isMutable(type: KaType): Boolean = mutableClasses(type).any()
