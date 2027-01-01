package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtTypeReference

/**
 * Reports definitely mutable collection types, expressions that produce mutable collections, and
 * declarations that alias them, since shared mutable state can lead to unexpected behavior. Prefer
 * read-only collections and functional transformations. Run this rule with type resolution, for
 * example with `detektMain`.
 *
 * By default the rule checks every scope. Set `allowPrivate` to allow effectively private declarations
 * and `allowLocal` to allow work inside functions, lambdas, accessors and `init` blocks. Both options
 * leave exposed signatures checked. All configurations exempt the lambda bodies of resolved standard-library
 * builders (`buildList`, `buildSet`, and `buildMap`) and kotlinx.collections.immutable's `mutate`,
 * while checking other arguments and the enclosing API normally. Java platform types qualify only
 * when both bounds are definitely mutable. Java classes that are only `Iterable` or `Iterator`, such
 * as `java.nio.file.Path`, do not qualify; neither does a Java `Iterable.iterator()` call taken from
 * a source that does not qualify (unless overridden in Kotlin).
 *
 * Two kinds of mutable collection are left alone. A type is not reported when the simple or fully
 * qualified name of its class, of its typealias, or of a `Mutable*` interface that its class
 * implements matches one of the `allowedTypes` regexes. A class that the type extends does not
 * count, and a type parameter is allowed when every mutable bound it has is allowed. So is a value
 * read from a projection such as `Holder<out Buffer>` or `Holder<*>`. The default allows Compose's
 * snapshot collections (`SnapshotStateList`, `SnapshotStateMap`, and `SnapshotStateSet`), which are
 * observable state rather than plain collections. A declaration written as `MutableList<T>` is still
 * reported, and so is a mutable type argument inside an allowed type. And a call that builds a
 * collection as the argument of a Java function whose parameter is a mutable type, such as
 * `intent.putStringArrayListExtra(key, ArrayList(names))`, is not reported, since nothing read-only
 * fits there; a variable that holds the collection first still is.
 *
 * All configurations inspect written and inferred signatures, including constructor properties, receivers,
 * context and value parameters, nested type arguments, callback inputs and results, aliases,
 * bounded stars, and delegated properties. Written types, initializers, standard `by lazy`
 * expressions, and directly returned callbacks take precedence; remaining uncovered positions are
 * reported together on the declaration name (`"$name exposes mutable collections at ..."`). For
 * example, with local use allowed, `fun handlers() = listOf({ xs: MutableList<Int> -> xs.size })`
 * reports on `handlers`, whereas widening the element to `Any` or returning only the size removes
 * that exposure.
 *
 * A reported or explicitly accepted binding covers later uses in the same file (and across source
 * files when the declaration itself has a mutable type or is a read-only Java iterator property).
 * The rule follows stable reads of local or final `val` declarations in the same file and omits a
 * duplicate call only when every possible producing source is covered. Views such as `keys` and
 * `subList` share their source; copies such as `toMutableList()` create another. Known forwarding
 * calls include `also`, `apply`, `let`, `run`, `with`, `use`, `fold`, `reduce`, and `withContext`;
 * opaque helpers (even inline ones) check their callback body and returned collection independently.
 * Suppressing a declaration or its written declaration type accepts the binding; suppressing only a
 * factory, getter body, callback, or cast hides that site only and can move the finding to the first
 * visible use. Suppressing one active rule instance can leave an outer use reportable by another
 * instance. The rule does not infer value identity from assignments, overrides, smart casts, generic
 * reads such as `box.value`, arbitrary iteration, or indirect delegates. A recursive getter cannot
 * cover itself, so each unproven recursive path retains its first visible forwarding call.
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
 * val selected = remember { mutableStateListOf<String>() }
 * </compliant>
 */
class AvoidMutableCollections(config: Config) :
    Rule(
        config,
        "Using mutable collections can lead to unexpected behavior.",
    ),
    RequiresAnalysisApi {
    @Suppress("BooleanPropertyNaming")
    @Configuration("allow mutable collections in effectively private declarations")
    private val allowPrivate: Boolean by config(false)

    @Suppress("BooleanPropertyNaming")
    @Configuration("allow mutable collections in function, lambda, accessor and init bodies")
    private val allowLocal: Boolean by config(false)

    @Configuration(
        "regexes of types that are not reported, matched against the simple or fully qualified name of the " +
            "type's class, its typealias, or its Mutable* supertype, e.g. Compose's snapshot collections",
    )
    private val allowedTypes: List<Regex> by config(DEFAULT_ALLOWED_TYPES) { it.map(String::toRegex) }

    private val suppressions = RuleSuppressions(config, ruleName.value)

    // Tests can compare work across inputs without retaining any PSI, types or symbols.
    @Suppress("AvoidVarsExceptWithDelegate")
    internal var lastWork: MutableCollectionAnalysis.Work? = null
        private set

    // The file visit runs inside one analysis session, aside from narrow code-fragment resolution
    // for type annotations nested in anonymous function context parameters.
    override fun visit(root: KtFile) {
        lastWork = null
        analyzeWithSession(root) {
            val scopes = MutableStateScopes(
                isPrivateAllowed = allowPrivate,
                isLocalAllowed = allowLocal,
                hasExposedOverrideResult = { addsExposedOverrideResult(it) },
            )
            val analysis = MutableCollectionAnalysis(
                session = this,
                scopes = scopes,
                allowedTypes = AllowedCollectionTypes(allowedTypes),
                suppressions = suppressions,
            )
            root.accept(Collector(analysis))
            val result = analysis.result()
            lastWork = result.work
            result.findings.forEach(::report)
        }
    }

    private class Collector(private val analysis: MutableCollectionAnalysis) : KtTreeVisitorVoid() {
        override fun visitCallExpression(expression: KtCallExpression) {
            super.visitCallExpression(expression)
            analysis.collectCall(expression)
        }

        override fun visitProperty(property: KtProperty) {
            super.visitProperty(property)
            analysis.valueExpression(property)?.reportInferredMutableType()
            analysis.collectSignature(property)
        }

        override fun visitNamedFunction(function: KtNamedFunction) {
            super.visitNamedFunction(function)
            function.bodyExpression?.reportInferredMutableType()
            analysis.collectSignature(function)
        }

        override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) {
            super.visitLambdaExpression(lambdaExpression)
            analysis.collectSignature(lambdaExpression.functionLiteral)
        }

        override fun visitDestructuringDeclarationEntry(entry: KtDestructuringDeclarationEntry) {
            super.visitDestructuringDeclarationEntry(entry)
            analysis.reportableComponentType(entry)?.let { analysis.candidates.record(entry, it) }
            analysis.collectSignature(entry)
        }

        override fun visitTypeReference(typeReference: KtTypeReference) {
            super.visitTypeReference(typeReference)
            analysis.reportableType(typeReference)?.let { analysis.candidates.record(typeReference, it) }
        }

        private fun KtExpression.reportInferredMutableType() {
            val type = analysis.reportableInferredType(this) ?: return
            analysis.candidates.record(KtPsiUtil.safeDeparenthesize(this), type)
        }
    }
}

// Identical inherited results are already checked where the supertype declares them. A narrower override
// can still return a mutable collection to callers of a read-only signature.
private fun KaSession.addsExposedOverrideResult(declaration: KtCallableDeclaration): Boolean {
    val symbol = declaration.symbol as? KaCallableSymbol ?: return false
    val inherited = symbol.allOverriddenSymbols
        .map { it.fakeOverrideOriginal }
        .filter { isExposedFromDeclaringType(it) }
        .toList()
    return inherited.isNotEmpty() && inherited.none { symbol.returnType.semanticallyEquals(it.returnType) }
}

// Compose's snapshot collections notify their readers of every change, which is what makes them state.
private val DEFAULT_ALLOWED_TYPES = listOf("SnapshotStateList", "SnapshotStateMap", "SnapshotStateSet")
