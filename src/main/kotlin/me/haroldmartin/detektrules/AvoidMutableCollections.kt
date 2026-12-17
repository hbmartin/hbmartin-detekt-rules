package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.config
import dev.detekt.api.valueOrDefault
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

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
 * variable whose declaration was reported, e.g. `source.apply { clear() }`, are not reported again, and neither
 * are later uses of a suppressed declaration. When a suppressed lambda, anonymous function, or cast passes its
 * collection out to a call, the call is reported instead.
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
 * so a later use of an already reported collection through one of those is reported again. With
 * `allowPrivateAndLocal`, a lambda whose signature reaches a public result only through a local variable,
 * a container, an object property/callback registration, or another call (e.g.
 * `fun handlers() = listOf({ items: MutableList<Int> -> items.size })`) is not reported, nor are non-`lazy`
 * delegated properties or inferred nested mutable container types.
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

    // Detekt matches `@Suppress` against the rule instance's ID, e.g. `AvoidMutableCollections/strict`, which a
    // rule can't read. Accept every instance of this rule in the rule set's config: the rule uses suppression only
    // to report an outer expression again, so an extra name can't hide a finding.
    private val instanceIds = config.parent?.subConfigKeys().orEmpty()
        .filter { it.startsWith("${ruleName.value}/") } + ruleName.value

    private val suppressionNames = instanceIds.flatMap { id ->
        listOf(id, "$HBMARTIN_RULE_SET_ID.$id", "$HBMARTIN_RULE_SET_ID:$id")
    }.toSet() + setOf(HBMARTIN_RULE_SET_ID, "ALL", "all", "All") +
        config.valueOrDefault(Config.ALIASES_KEY, emptyList<String>())

    // The whole file visit runs inside one analysis session, which the analysis holds until the visit ends.
    @Suppress("AvoidVarsExceptWithDelegate")
    private var fileAnalysis: MutableCollectionAnalysis? = null

    private val analysis: MutableCollectionAnalysis
        get() = checkNotNull(fileAnalysis) { "Collection analysis requires an active file visit" }

    override fun visit(root: KtFile) {
        analyzeWithSession(root) {
            fileAnalysis = MutableCollectionAnalysis(this, allowPrivateAndLocal, ::isSuppressedAt)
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
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        function.bodyExpression?.reportInferredMutableType()
        analysis.reportableExposedReturn(function)?.let { reportMutableCollection(function, it) }
    }

    override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) {
        super.visitLambdaExpression(lambdaExpression)
        analysis.reportableExposedReturn(lambdaExpression.functionLiteral)
            ?.let { reportMutableCollection(lambdaExpression, it) }
    }

    override fun visitDestructuringDeclarationEntry(entry: KtDestructuringDeclarationEntry) {
        super.visitDestructuringDeclarationEntry(entry)
        analysis.reportableComponentType(entry)?.let { reportMutableCollection(entry, it) }
    }

    override fun visitTypeReference(typeReference: KtTypeReference) {
        super.visitTypeReference(typeReference)
        analysis.reportableType(typeReference)?.let { reportMutableCollection(typeReference, it) }
    }

    private fun reportMutableCollection(element: KtElement, type: String) {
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

    // Match Detekt's annotation suppression of an expression whose value flows out to a later one.
    private fun isSuppressedAt(element: KtElement): Boolean = element.parentsWithSelf
        .filterIsInstance<KtAnnotated>()
        .flatMap { it.annotationEntries.asSequence() }
        .filter { it.typeReference?.text in SUPPRESSION_ANNOTATIONS }
        .flatMap { it.valueArguments.asSequence() }
        .mapNotNull { it.getArgumentExpression()?.text }
        .any { argument ->
            val withoutPrefix = SUPPRESSION_PREFIX.replace(input = argument, replacement = "")
            withoutPrefix.replace(oldValue = "\"", newValue = "") in suppressionNames
        }

    private companion object {
        val SUPPRESSION_ANNOTATIONS = setOf("Suppress", "SuppressWarnings")
        val SUPPRESSION_PREFIX = Regex("detekt[.:]", RegexOption.IGNORE_CASE)
    }
}
