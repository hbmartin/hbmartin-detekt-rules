package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import io.gitlab.arturbosch.detekt.api.config
import io.gitlab.arturbosch.detekt.api.internal.Configuration
import io.gitlab.arturbosch.detekt.api.internal.RequiresTypeResolution
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.types.KotlinType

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
 * delegate using Kotlin's standard `Lazy.getValue` is reported at the delegate expression. Later uses of an
 * already-reported value, e.g. `source.add(1)` or
 * `source.apply { clear() }`, are not reported again. Expressions inside the standard library
 * collection builders (`buildList`, `buildSet`, and `buildMap`) and kotlinx.collections.immutable's
 * `mutate` are not reported, since their whole purpose is localized mutation that produces a read-only
 * collection. Set `allowPrivateAndLocal` to allow mutable collections in private declarations and local
 * scopes (function, lambda, accessor, and `init` bodies); a non-private function or property whose
 * inferred type exposes a mutable collection or a callback's mutable signature is still reported. A use
 * through a smart cast is covered by an earlier reportable `is` check or `as` cast in the same declaration
 * when it still refers to the checked value or to a value that was itself reported. A generic property
 * read, e.g. `box.value`, is covered by the receiver's declared type argument or a reported constructor or
 * `to` argument that supplies the value. The rule can trace elements through iteration from known
 * collection factories or from a collection's declared type argument, e.g. `it.value` for
 * `groups: Map<String, MutableList<Int>>` in `groups.forEach { ... }`. For standard delegates
 * such as `lazyOf` or `Delegates.notNull`, every possible source must identify a reported value or type.
 * When any source is unknown, the rule keeps the reportable use.
 * Platform types from Java interop, e.g. `(MutableList..List)`, are not reported since they are only
 * possibly mutable.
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
@RequiresTypeResolution
class AvoidMutableCollections(config: Config) : Rule(config) {
    override val issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.CodeSmell,
        description = "Using mutable collections can lead to unexpected behavior.",
        debt = Debt.TWENTY_MINS,
    )

    @Suppress("BooleanPropertyNaming")
    @Configuration(
        "allow mutable collections in private declarations and local scopes (function, lambda, accessor, " +
            "and init bodies), except where a non-private declaration's inferred type is mutable",
    )
    private val allowPrivateAndLocal: Boolean by config(false)

    // Detekt supplies the binding context when a file visit begins.
    @Suppress("AvoidVarsExceptWithDelegate")
    private var fileAnalysis: MutableCollectionAnalysis? = null

    private val analysis: MutableCollectionAnalysis
        get() = checkNotNull(fileAnalysis) { "Collection analysis requires an active file visit" }

    override fun visit(root: KtFile) {
        val languageVersion = compilerResources?.languageVersionSettings ?: LanguageVersionSettingsImpl.DEFAULT
        fileAnalysis = MutableCollectionAnalysis(bindingContext, allowPrivateAndLocal, languageVersion)
        try {
            super.visit(root)
        } finally {
            fileAnalysis = null
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        analysis.reportableCallType(expression)?.let { reportMutableCollection(expression, it) }
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        property.valueExpression(bindingContext)?.reportInferredMutableType(property)
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        function.bodyExpression?.reportInferredMutableType(function)
    }

    override fun visitDestructuringDeclarationEntry(entry: KtDestructuringDeclarationEntry) {
        super.visitDestructuringDeclarationEntry(entry)
        analysis.reportableComponentType(entry)?.let { reportMutableCollection(entry, it) }
    }

    override fun visitTypeReference(typeReference: KtTypeReference) {
        super.visitTypeReference(typeReference)
        analysis.reportableType(typeReference)?.let { reportMutableCollection(typeReference, it) }
    }

    private fun reportMutableCollection(element: KtElement, type: KotlinType) {
        report(
            CodeSmell(
                issue = issue,
                entity = Entity.from(element),
                message = "Mutable collection type $type used in ${element.text}",
            ),
        )
    }

    private fun KtExpression.reportInferredMutableType(declaration: KtNamedDeclaration) {
        val type = analysis.reportableInferredType(this, declaration) ?: return
        reportMutableCollection(KtPsiUtil.safeDeparenthesize(this), type)
    }
}
