package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTypeReference

/**
 * Reports declarations of mutable collection types, e.g. `MutableList`, since shared mutable state
 * can lead to unexpected behavior. Prefer read-only collections and functional transformations.
 * Findings cover explicit types (of properties, parameters, receivers, and return values), expressions that
 * create or return a mutable collection, and individual untyped declarations that alias an existing mutable
 * value, e.g. `val alias = source`. A call that returns the same value or a view of it, e.g. `also`,
 * `let { it }`, `run { ... }`, or `keys`, shares the original collection. A lambda's result counts as the
 * call's result only for standard library and kotlinx.coroutines calls known to return it, e.g. `run`, `with`,
 * `use`, `getOrElse`, `fold`, or `withContext`; with any other call, such as your own inline helper, the
 * collection is reported both inside the lambda and where the call's result is declared. A `by lazy { ... }`
 * delegate using Kotlin's standard `Lazy.getValue` is reported at the delegate expression. Later uses of a
 * variable whose declaration was reported or suppressed, e.g. `source.apply { clear() }`, are covered by the
 * declaration. Suppressing only an initializer, getter body, callback, or cast can move the finding to an
 * unsuppressed use if the collection has no other covered source. The rule follows a local or final `val` to
 * its source when it can determine the value read. Assignments and overrides can supply a different collection.
 * Expressions inside the standard library collection builders (`buildList`, `buildSet`, and `buildMap`) and
 * kotlinx.collections.immutable's `mutate` are not reported, since their whole purpose is localized mutation
 * that produces a read-only collection. Set `allowPrivateAndLocal` to allow mutable collections in private
 * declarations and local scopes (function, lambda, accessor, and `init` bodies); a non-private function or
 * property whose inferred type exposes a mutable collection, or that returns a lambda with a mutable collection
 * in its signature, is still reported. Platform types from Java interop, e.g. `(MutableList..List)`, are not
 * reported since they are only possibly mutable.
 *
 * The rule decides from types and the shape of each expression, without flow analysis. It doesn't follow
 * values through smart casts, generic reads such as `box.value`, iteration, or delegates other than `lazy`,
 * so a later use of an already reported collection through one of those is reported again.
 * In both modes the rule checks the resolved signature, including nested arguments, callback inputs and
 * results, aliases, bounded stars and delegated properties. It reports remaining positions together on the
 * declaration name. For example, with local use allowed, `fun handlers() = listOf({ xs: MutableList<Int> ->
 * xs.size })` reports on `handlers`. Returning only the size or widening the element to `Any` removes the
 * exposure. A delegate can expose a mutable type without proving where the value came from.
 *
 * <noncompliant>
 * val things = mutableListOf("hi")
 * fun makeThings(): MutableList<String> = mutableListOf()
 * fun alias(source: MutableList<String>) = source
 * </noncompliant>
 *
 * <compliant>
 * val things = listOf("hi")
 * val builtThings = buildList { add("hi") }
 * val persisted = persistentListOf("hi").mutate { it.add("bye") }
 * </compliant>
 */
class AvoidMutableCollections(config: Config) :
    Rule(
        config,
        "Using mutable collections can lead to unexpected behavior.",
    ),
    RequiresAnalysisApi {
    @Suppress("BooleanPropertyNaming")
    @Configuration(
        "allow mutable collections in private declarations and local scopes (function, lambda, accessor, " +
            "and init bodies), except where a non-private declaration's inferred type is mutable",
    )
    private val allowPrivateAndLocal: Boolean by config(false)

    private val suppressions = MutableCollectionSuppressions(config, ruleName.value)

    // The whole file visit runs inside one analysis session, which the analysis holds until the visit ends.
    @Suppress("AvoidVarsExceptWithDelegate")
    private var fileAnalysis: MutableCollectionAnalysis? = null

    private val analysis: MutableCollectionAnalysis
        get() = checkNotNull(fileAnalysis) { "Collection analysis requires an active file visit" }

    override fun visit(root: KtFile) {
        analyzeWithSession(root) {
            fileAnalysis = MutableCollectionAnalysis(this, allowPrivateAndLocal, suppressions)
            try {
                super.visit(root)
            } finally {
                fileAnalysis = null
            }
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        analysis.reportableCallType(expression)?.let { reportMutableCollection(expression, it) }
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        analysis.valueExpression(property)?.reportInferredMutableType()
        reportSignature(property)
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        function.bodyExpression?.reportInferredMutableType()
        analysis.reportableExposedReturn(function)?.let { reportMutableCollection(function, it) }
        reportSignature(function)
    }

    private fun reportSignature(declaration: KtCallableDeclaration) {
        val name = declaration.name ?: return
        val positions = analysis.reportableResultArguments(declaration)
        if (positions.isNotEmpty()) {
            report(
                Finding(
                    entity = Entity.atName(declaration),
                    message = "$name exposes mutable collections at ${positions.joinToString()}",
                ),
            )
        }
    }

    override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) {
        super.visitLambdaExpression(lambdaExpression)
        analysis.reportableExposedReturn(lambdaExpression.functionLiteral)
            ?.let { reportMutableCollection(lambdaExpression, it) }
    }

    override fun visitDestructuringDeclarationEntry(entry: KtDestructuringDeclarationEntry) {
        super.visitDestructuringDeclarationEntry(entry)
        analysis.reportableComponentType(entry)?.let { reportMutableCollection(entry, it) }
        reportSignature(entry)
    }

    override fun visitTypeReference(typeReference: KtTypeReference) {
        super.visitTypeReference(typeReference)
        analysis.reportableType(typeReference)?.let { reportMutableCollection(typeReference, it) }
    }

    private fun reportMutableCollection(element: KtElement, type: String) {
        analysis.recordSite(element)
        report(
            Finding(
                entity = Entity.from(element),
                message = "Mutable collection type $type used in ${element.text}",
            ),
        )
    }

    private fun KtExpression.reportInferredMutableType() {
        val type = analysis.reportableInferredType(this) ?: return
        reportMutableCollection(KtPsiUtil.safeDeparenthesize(this), type)
    }
}
