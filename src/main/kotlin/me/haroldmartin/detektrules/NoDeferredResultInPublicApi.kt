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
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.psi.KtElement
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
            (function.symbol as? KaCallableSymbol)?.let { isUnaccountedDeferredExposure(it) } == true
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
            (property.symbol as? KaPropertySymbol)?.let { isUnaccountedDeferredExposure(it) } == true
        }
        if (isExposing) reportProperty(property, property.name)
    }

    override fun visitParameter(parameter: KtParameter) {
        super.visitParameter(parameter)
        if (!parameter.hasValOrVar()) return
        val isExposing = analyzeWithSession(parameter) {
            (parameter.symbol as? KaValueParameterSymbol)?.primaryConstructorProperty
                ?.let { isUnaccountedDeferredExposure(it) } == true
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
// any depth. Aliases are expanded.
private fun KaSession.mentionsDeferred(type: KaType, depth: Int): Boolean {
    val expanded = type.unwrap().fullyExpandedType
    val isDeferred = expanded.fqNameString == DEFERRED_FQ_NAME
    val nested = when (expanded) {
        is KaFunctionType -> listOf(expanded.returnType)
        is KaClassType -> expanded.allTypeArguments.mapNotNull { it.type }
        is KaTypeParameterType -> expanded.symbol.upperBounds
        else -> emptyList()
    }
    val isNested = depth < MAX_TYPE_DEPTH && nested.any { mentionsDeferred(it, depth + 1) }
    return isDeferred || isNested
}

private val OVERRIDE_ORIGINS = setOf(KaSymbolOrigin.SUBSTITUTION_OVERRIDE, KaSymbolOrigin.INTERSECTION_OVERRIDE)

private const val DEFERRED_FQ_NAME = "kotlinx.coroutines.Deferred"

private const val MAX_TYPE_DEPTH = 8
