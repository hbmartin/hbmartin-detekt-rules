package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.isPublic

/**
 * Reports public functions and properties with an explicitly declared `Deferred` type. Returning a
 * `Deferred` leaks the concurrency implementation to callers and makes crashes hard to trace when
 * `await()` is called far from where the failure happened. Prefer a suspend function returning the
 * awaited value. Declarations with inferred types are not detected.
 *
 * <noncompliant>
 * fun fetchThing(): Deferred<Thing> = scope.async { api.getThing() }
 * </noncompliant>
 *
 * <compliant>
 * suspend fun fetchThing(): Thing = api.getThing()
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
        if (!function.isReportableDeclaration()) return
        if (function.typeReference?.isDeferredType() != true) return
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
        if (!property.isReportableDeclaration()) return
        if (property.typeReference?.isDeferredType() != true) return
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

private fun KtTypeReference.isDeferredType(): Boolean =
    analyzeWithSession(this) { type.fqNameString == "kotlinx.coroutines.Deferred" }
