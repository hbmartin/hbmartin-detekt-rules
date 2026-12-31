package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaScriptSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolVisibility
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty

/**
 * Reports public functions, properties, and primary constructor `val`/`var` properties whose declared
 * or inferred type is `Deferred` or holds one, as `List<Deferred<Thing>>` and `() -> Deferred<Thing>`
 * do. Returning a `Deferred` leaks the concurrency implementation to callers and makes crashes hard
 * to trace when `await()` is called far from where the failure happened. Prefer a suspend function
 * returning the awaited value. Members of non-public or local classes are not reported, and an
 * override is reported only when it introduces a `Deferred` exposure not already present on an
 * overridden public declaration.
 *
 * An `expect` class counts as a `Deferred` when its `actual` typealias stands for one, whichever of
 * their files detekt reads first. An `expect` declaration and its `actual` one are reported once. It
 * is the `expect` declaration when that one is public and its type mentions `Deferred` in common code,
 * since the `actual` one has to match it. Otherwise it is the `actual` one, on each platform: when only
 * an `actual` typealias shows that the type stands for a `Deferred`, directly or through other
 * typealiases, and when the `expect` declaration is not public, as `public actual fun` is allowed for
 * an `internal expect fun`. When one detekt run covers the sources of several platforms, a typealias
 * for `Deferred` on one of them can count for all.
 *
 * <noncompliant>
 * fun fetchThing(): Deferred<Thing> = scope.async { api.getThing() }
 * fun fetchOther() = scope.async { api.getOther() }
 * fun fetchAll(): List<Deferred<Thing>> = ids.map { scope.async { api.getThing(it) } }
 * </noncompliant>
 *
 * <compliant>
 * suspend fun fetchThing(): Thing = api.getThing()
 * suspend fun fetchAll(): List<Thing> = coroutineScope { ids.map { async { api.getThing(it) } }.awaitAll() }
 * </compliant>
 */
class NoDeferredResultInPublicApi(config: Config) :
    Rule(
        config,
        "Public declarations should not expose Deferred results. " +
            "Prefer a suspend function returning the awaited value.",
    ),
    RequiresAnalysisApi {
    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        if (function.isLocal) return
        val isExposing = analyzeWithSession(function) {
            (function.symbol as? KaCallableSymbol)
                ?.takeIf { isUnaccountedDeferredExposure(it) }
                ?.let { !isLeftToCounterpart(function, it) } == true
        }
        if (isExposing) {
            report(
                Finding(
                    entity = Entity.from(function),
                    message = "${function.name ?: "Function"} should return the awaited value from a suspend " +
                        "function instead of a Deferred.",
                ),
            )
        }
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.isLocal) return
        val isExposing = analyzeWithSession(property) {
            (property.symbol as? KaPropertySymbol)
                ?.takeIf { isUnaccountedDeferredExposure(it) }
                ?.let { !isLeftToCounterpart(property, it) } == true
        }
        if (isExposing) reportProperty(property, property.name)
    }

    override fun visitParameter(parameter: KtParameter) {
        super.visitParameter(parameter)
        if (!parameter.hasValOrVar()) return
        val isExposing = analyzeWithSession(parameter) {
            (parameter.symbol as? KaValueParameterSymbol)?.primaryConstructorProperty
                ?.takeIf { isUnaccountedDeferredExposure(it) }
                ?.let { !isLeftToCounterpart(parameter, it) } == true
        }
        if (isExposing) reportProperty(parameter, parameter.name)
    }

    private fun reportProperty(declaration: KtElement, name: String?) {
        report(
            Finding(
                entity = Entity.from(declaration),
                message = "${name ?: "Property"} should not expose a Deferred, " +
                    "prefer exposing the awaited value.",
            ),
        )
    }
}

private fun KaSession.isUnaccountedDeferredExposure(callable: KaCallableSymbol): Boolean =
    isEffectivelyPublic(callable) && mentionsDeferred(callable.returnType, depth = 0) && !hasDeferredAncestor(callable)

// Public only when both the declaration and every enclosing class or object are public.
private fun KaSession.isEffectivelyPublic(symbol: KaDeclarationSymbol): Boolean =
    generateSequence(symbol) { it.containingDeclaration }
        .takeWhile { it !is KaScriptSymbol }
        .all { it.visibility == KaSymbolVisibility.PUBLIC }

// A substituted override can expose `Deferred` even when the declaration it overrides returned a generic `T`.
private fun KaSession.hasDeferredAncestor(callable: KaCallableSymbol): Boolean = callable.allOverriddenSymbols
    .map { it.fakeOverrideOriginal }
    .filter { it.origin !in OVERRIDE_ORIGINS }
    .any { isEffectivelyPublic(it) && mentionsDeferred(it.returnType, depth = 0) }

// `Deferred` itself, a type parameter bounded by it, or one held inside type arguments or a function's return type at
// any depth. Aliases are expanded, and so is an `expect` class whose `actual` declaration is a typealias.
private fun KaSession.mentionsDeferred(type: KaType, depth: Int): Boolean {
    val actualTypes = type.expandedSymbol?.let { actualsOf(it) }.orEmpty()
        .filterIsInstance<KaTypeAliasSymbol>()
        .map { it.expandedType }
    val nested = heldTypes(type).asSequence() + actualTypes
    val isNested = depth < MAX_TYPE_DEPTH && nested.any { mentionsDeferred(it, depth + 1) }
    return isDeferred(type) || isNested
}

private fun KaSession.isDeferred(type: KaType): Boolean =
    type.fullyExpandedType.unwrap().fqNameString == DEFERRED_FQ_NAME

private fun KaSession.heldTypes(type: KaType): List<KaType> = when (val expanded = type.fullyExpandedType.unwrap()) {
    is KaFunctionType -> listOf(expanded.returnType)
    is KaClassType -> expanded.allTypeArguments.mapNotNull { it.type }
    is KaTypeParameterType -> expanded.symbol.upperBounds
    else -> emptyList()
}

// An `actual` declaration has to have the type of its `expect` declaration, which is checked where it is written. It
// can be more visible than that one, though, and a `Deferred` that an `internal expect fun` hides is then exposed only
// here. What an `actual` typealias expands to on its platform does not show in the `expect` declaration either. In both
// cases the `actual` declaration is the one to report, on each platform.
private fun KaSession.isLeftToCounterpart(declaration: KtNamedDeclaration, callable: KaCallableSymbol): Boolean = when {
    declaration.hasModifier(KtTokens.ACTUAL_KEYWORD) -> {
        val expects = expectsFor(declaration).map { it.symbol }.filterIsInstance<KaCallableSymbol>()
        expects.map { isEffectivelyPublic(it) && showsDeferred(it.returnType, depth = 0) }.toSet() == setOf(true)
    }

    declaration.isExpected -> {
        !showsDeferred(callable.returnType, depth = 0) && actualsFor(declaration).any()
    }

    else -> {
        false
    }
}

// Whether common code shows the `Deferred`, without what an `actual` typealias expands to.
private fun KaSession.showsDeferred(type: KaType, depth: Int): Boolean {
    val aliases = aliasTypes(type)
    val isHidden = aliases.any { it.symbol.isActual }
    val written = aliases.flatMap { it.allTypeArguments }.mapNotNull { it.type }
    val held = if (isHidden) written else heldTypes(type).asSequence()
    val isHeld = depth < MAX_TYPE_DEPTH && held.any { showsDeferred(it, depth + 1) }
    val isShown = !isHidden && isDeferred(type)
    return isShown || isHeld
}

private val OVERRIDE_ORIGINS = setOf(KaSymbolOrigin.SUBSTITUTION_OVERRIDE, KaSymbolOrigin.INTERSECTION_OVERRIDE)

private const val DEFERRED_FQ_NAME = "kotlinx.coroutines.Deferred"

private const val MAX_TYPE_DEPTH = 8
