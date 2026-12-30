package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.isPublic

/**
 * Reports public functions and properties whose declared or inferred type is a `Deferred` or holds
 * one, as `List<Deferred<Thing>>` and `() -> Deferred<Thing>` do. Returning a `Deferred` leaks the
 * concurrency implementation to callers and makes crashes hard to trace when `await()` is called far
 * from where the failure happened. Prefer a suspend function returning the awaited value. Overrides
 * are not reported, since the declaration that they override is.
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
        if (!function.isReportableDeclaration() || !function.exposesDeferred()) return
        report(
            Finding(
                entity = Entity.from(function),
                message = "${function.name ?: "Function"} should return the awaited value from a suspend " +
                    "function instead of a Deferred.",
            ),
        )
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (!property.isReportableDeclaration() || !property.exposesDeferred()) return
        report(
            Finding(
                entity = Entity.from(property),
                message = "${property.name ?: "Property"} should not expose a Deferred, " +
                    "prefer exposing the awaited value.",
            ),
        )
    }
}

private fun KtNamedFunction.isReportableDeclaration(): Boolean =
    isPublic && !isLocal && !hasModifier(KtTokens.OVERRIDE_KEYWORD)

private fun KtProperty.isReportableDeclaration(): Boolean =
    isPublic && !isLocal && !hasModifier(KtTokens.OVERRIDE_KEYWORD)

// The symbol's type is the written one where there is one and the inferred one otherwise.
private fun KtCallableDeclaration.exposesDeferred(): Boolean = analyzeWithSession(this) {
    (symbol as? KaCallableSymbol)?.run { mentionsDeferred(returnType, depth = 0) } == true
}

// The type itself, or one of its type arguments at any depth, which covers the result of a function type too.
// Aliases are expanded.
private fun KaSession.mentionsDeferred(type: KaType, depth: Int): Boolean {
    val expanded = type.unwrap().fullyExpandedType
    val arguments = (expanded as? KaClassType)?.allTypeArguments.orEmpty()
    val isDeferred = expanded.fqNameString == DEFERRED_FQ_NAME
    val isNested = !isDeferred && depth < MAX_TYPE_DEPTH &&
        arguments.any { it.type?.let { nested -> mentionsDeferred(nested, depth + 1) } == true }
    return isDeferred || isNested
}

private const val DEFERRED_FQ_NAME = "kotlinx.coroutines.Deferred"

private const val MAX_TYPE_DEPTH = 8
