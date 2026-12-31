package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaScriptSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtModifierListOwner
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
 * mutability that is not already covered by an inherited declaration. An `actual` declaration is not
 * reported: it has to match its `expect` declaration, which is reported where it is written. One whose
 * type involves an `actual` class or typealias (directly, through a typealias, as a supertype, or as
 * a type-parameter bound) is still checked unless its corresponding `expect` class already exposes
 * mutability, since `expect class Bag` does not show that `actual class Bag` is a `MutableList`.
 * Local declarations, private declarations, and members of private or local classes are exempt, and
 * so is a function that returns one of its own type parameters, such as
 * `fun <C : MutableCollection<T>> copyTo(destination: C): C`, since its caller chooses that type.
 * Types matching a regex in `allowedTypes` are permitted, including import aliases in explicit type
 * annotations and type parameters whose mutable upper bounds are all allowed.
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
                ?.takeUnless { isLeftToExpect(property, it) }
                ?.let { isUnaccountedMutableExposure(it, property.declaredTypeReference) }
        }
        if (isExposedMutable == true) reportExposedMutable(property)
    }

    override fun visitParameter(parameter: KtParameter) {
        super.visitParameter(parameter)
        if (!parameter.hasValOrVar()) return
        val isExposedMutable = analyzeWithSession(parameter) {
            (parameter.symbol as? KaValueParameterSymbol)?.primaryConstructorProperty
                ?.takeUnless { isLeftToExpect(parameter, it) }
                ?.let { isUnaccountedMutableExposure(it, parameter.typeReference) }
        }
        if (isExposedMutable == true) reportExposedMutable(parameter)
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        if (function.isLocal) return
        val isExposedMutable = analyzeWithSession(function) {
            !returnsOwnTypeParameter(function.symbol) &&
                !isLeftToExpect(function, function.symbol) &&
                isUnaccountedMutableExposure(function.symbol, function.typeReference)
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
        return isExposed(callable) && isMutable(declaredType) && !isAllowed(declaredType, typeReference)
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
    // `T : MutableList<Int>`. A type parameter is allowed when every mutable upper bound is allowed.
    private fun KaSession.isAllowedType(type: KaType, visited: Set<KaTypeParameterSymbol> = emptySet()): Boolean {
        val unwrapped = type.fullyExpandedType.unwrap()
        val own = unwrapped.expandedSymbol
        val supertypes = if (own != null && !own.isMutableNamed) mutableSupertypes(type) else emptyList()
        val names = (listOfNotNull(own) + aliasSymbols(type) + supertypes).flatMap {
            listOfNotNull(it.name?.asString(), it.classId?.run { asSingleFqName().asString() })
        }
        val parameter = (unwrapped as? KaTypeParameterType)?.run { symbol.takeUnless { it in visited } }
        val isAllowedByBounds = parameter?.let { param ->
            val mutableBounds = param.upperBounds.map { it.upperBoundIfFlexible() }.filter { isMutable(it) }
            mutableBounds.isNotEmpty() && mutableBounds.all { isAllowedType(it, visited + param) }
        } == true
        return names.any { name -> allowedTypes.any { it.matches(name) } } || isAllowedByBounds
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
private fun KaSession.isExposed(symbol: KaDeclarationSymbol): Boolean =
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
// nothing of `actual class Bag : MutableList<Int>`. So a declaration whose type involves a mutable `actual` class or
// typealias is checked on each platform unless its corresponding `expect` class already exposes mutability.
@OptIn(KaExperimentalApi::class)
private fun KaSession.isLeftToExpect(declaration: KtModifierListOwner, callable: KaCallableSymbol): Boolean {
    if (!declaration.hasModifier(KtTokens.ACTUAL_KEYWORD)) return false
    val type = callable.returnType.upperBoundIfFlexible()
    return mutableActualSymbols(type).none { actual ->
        val expects = actual.getExpectsForActual().filterIsInstance<KaClassSymbol>()
        expects.isEmpty() || expects.none { isMutable(it.defaultType) }
    }
}

private fun KaSession.mutableActualSymbols(
    type: KaType,
    visited: Set<KaTypeParameterSymbol> = emptySet(),
): Sequence<KaClassLikeSymbol> {
    val unwrapped = type.unwrap()
    val direct = sequenceOf(type) + unwrapped.allSupertypes
    val symbols = direct.flatMap { aliasSymbols(it) + listOfNotNull(it.unwrap().expandedSymbol) }
    val parameter = (unwrapped as? KaTypeParameterType)?.run { symbol.takeUnless { it in visited } }
    val fromBounds = parameter?.let { param ->
        param.upperBounds.asSequence().flatMap { mutableActualSymbols(it, visited + param) }
    }.orEmpty()
    return symbols.filter { symbol ->
        val underlying = when (symbol) {
            is KaClassSymbol -> symbol.defaultType
            is KaTypeAliasSymbol -> symbol.expandedType.upperBoundIfFlexible()
        }
        symbol.isActual && isMutable(underlying)
    } + fromBounds
}

private fun KaSession.aliasSymbols(type: KaType): Sequence<KaClassLikeSymbol> =
    generateSequence(type.abbreviation) { (it.symbol as? KaTypeAliasSymbol)?.run { expandedType.abbreviation } }
        .map { it.symbol }

internal val KtProperty.declaredTypeReference: KtTypeReference?
    get() = typeReference ?: getter?.typeReference

private tailrec fun KtTypeElement?.writtenTypeName(): String? = when (this) {
    is KtNullableType -> innerType.writtenTypeName()
    is KtUserType -> referencedName
    else -> null
}

private val KaClassLikeSymbol.isMutableNamed: Boolean
    get() = this is KaClassSymbol && name?.run { asString().startsWith("Mutable") } == true

private fun KaSession.mutableSupertypes(type: KaType): List<KaClassSymbol> = mutabilitySupertypes(type)
    .mapNotNull { it.lowerBoundIfFlexible().expandedSymbol }
    .filter { it.isMutableNamed }
    .toList()

private fun KaSession.isMutable(type: KaType): Boolean =
    type.expandedSymbol?.isMutableNamed == true || mutableSupertypes(type).isNotEmpty()
