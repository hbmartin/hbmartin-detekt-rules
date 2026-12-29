package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaScriptSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Reports properties and `val`/`var` constructor parameters that are visible outside their file or
 * class (public, protected, or internal) whose declared or inferred type is a `Mutable*` type, e.g.
 * `MutableStateFlow` or `MutableList`, or a subtype of one, e.g. `ArrayList`. Mutation by consumers
 * can lead to unexpected behavior, so prefer exposing a read-only type instead, e.g. with
 * `_mutableStateFlow.asStateFlow()`. An override is reported when it exposes mutability that is not
 * already covered by an inherited declaration. Local variables, private declarations, and members of
 * private or local classes are exempt. Types matching a regex in `allowedTypes` are permitted,
 * including import aliases in explicit type annotations. A Java class that can only be iterated,
 * e.g. `java.nio.file.Path`, is not reported, although Kotlin maps `java.lang.Iterable` to
 * `MutableIterable`.
 *
 * <noncompliant>
 * val state = MutableStateFlow(0)
 * class Cart(val items: MutableList<Item>)
 * </noncompliant>
 *
 * <compliant>
 * private val _state = MutableStateFlow(0)
 * val state = _state.asStateFlow()
 * class Cart(val items: List<Item>)
 * </compliant>
 */
class MutableTypeShouldBePrivate(config: Config) :
    Rule(
        config,
        "Do not expose as public variables Mutable* types, e.g. MutableStateFlow",
    ),
    RequiresAnalysisApi {
    @Configuration(
        "regexes of types that are allowed to be exposed, matched against the simple or fully qualified name of " +
            "the property's type, its typealias or import alias, or its Mutable* supertype",
    )
    private val allowedTypes: List<Regex> by config(emptyList<String>()) {
        it.map(String::toRegex)
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.isLocal) return
        val isExposedMutable = analyzeWithSession(property) {
            (property.symbol as? KaPropertySymbol)?.let { symbol ->
                isUnaccountedMutableExposure(
                    symbol,
                    property.declaredTypeReference,
                )
            }
        }
        if (isExposedMutable == true) reportExposedMutable(property)
    }

    override fun visitParameter(parameter: KtParameter) {
        super.visitParameter(parameter)
        if (!parameter.hasValOrVar()) return
        val isExposedMutable = analyzeWithSession(parameter) {
            (parameter.symbol as? KaValueParameterSymbol)?.primaryConstructorProperty
                ?.let { isUnaccountedMutableExposure(it, parameter.typeReference) }
        }
        if (isExposedMutable == true) reportExposedMutable(parameter)
    }

    private fun reportExposedMutable(declaration: KtNamedDeclaration) {
        report(
            Finding(
                entity = Entity.from(declaration),
                message = "${declaration.name ?: "Property"} should be private since it is a mutable type.",
            ),
        )
    }

    private fun KaSession.isUnaccountedMutableExposure(
        property: KaPropertySymbol,
        typeReference: KtTypeReference?,
    ): Boolean = exposesMutableType(property, typeReference) && !hasMutableAncestor(property)

    // A substituted type on an override can be mutable even though the declaration it overrides wasn't.
    private fun KaSession.hasMutableAncestor(property: KaPropertySymbol): Boolean = property.allOverriddenSymbols
        .filterIsInstance<KaPropertySymbol>()
        .map { it.fakeOverrideOriginal }
        .filterIsInstance<KaPropertySymbol>()
        .filter { it.origin !in OVERRIDE_ORIGINS }
        .any { exposesMutableType(it, it.sourceTypeReference()) }

    private fun KaSession.exposesMutableType(property: KaPropertySymbol, typeReference: KtTypeReference?): Boolean {
        val declaredType = property.returnType.upperBoundIfFlexible()
        return isExposed(property) && isMutable(declaredType) && !isAllowed(declaredType, typeReference)
    }

    private fun KaSession.isAllowed(type: KaType, typeReference: KtTypeReference?): Boolean =
        (allowlistNames(type) + listOfNotNull(typeReference?.typeElement.writtenTypeName()))
            .any { name -> allowedTypes.any { it.matches(name) } }
}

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

private fun KaPropertySymbol.sourceTypeReference(): KtTypeReference? = when (val declaration = psi) {
    is KtProperty -> declaration.declaredTypeReference
    is KtParameter -> declaration.typeReference
    else -> null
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

// `MutableIterable` and `MutableIterator` are left out when only a Java class names them, since Kotlin gives one of
// them to every Java class that can be iterated, e.g. `java.nio.file.Path`.
private fun KaSession.mutableSupertypes(type: KaType): List<KaClassSymbol> {
    val named = type.allSupertypes
        .mapNotNull { it.lowerBoundIfFlexible().expandedSymbol }
        .filter { it.isMutableNamed }
        .toList()
    val isJavaInherited = named.any { it.isJavaMappedIteration } && !declaresMutableIteration(type)
    return if (isJavaInherited) named.filterNot { it.isJavaMappedIteration } else named
}

private fun KaSession.isMutable(type: KaType): Boolean =
    type.expandedSymbol?.isMutableNamed == true || mutableSupertypes(type).isNotEmpty()

// The type's own class and typealias always count. The Mutable* supertypes only count when the type itself
// isn't Mutable*, so that allowing e.g. `MutableList` also allows `ArrayList`, but allowing
// `MutableSharedFlow` does not allow `MutableStateFlow`.
private fun KaSession.allowlistNames(type: KaType): List<String> {
    val own = type.expandedSymbol
    val owners = listOfNotNull<KaClassLikeSymbol>(own, type.abbreviation?.symbol)
    val supertypes = if (own?.isMutableNamed == true) emptyList() else mutableSupertypes(type)
    return (owners + supertypes).flatMap {
        listOfNotNull(it.name?.asString(), it.classId?.run { asSingleFqName().asString() })
    }
}
