package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor

/**
 * Reports a Compose `remember(keys) { ... }` whose calculation reads a value that can change between
 * compositions and that none of its keys mentions. `remember` runs the calculation again only when a
 * key changes, so the remembered value goes on using the old input. Add the value as a key, or, for a
 * callback that should not restart the calculation, read it through `rememberUpdatedState`.
 *
 * The values that count are the parameters of the functions and lambdas around the call, and local
 * delegated properties such as `var query by remember { mutableStateOf("") }`, which read their state
 * each time. A key mentions a value when the value's name appears anywhere in the key, so
 * `remember(user.id) { user.name }` is not reported. A `remember` without keys is not reported either:
 * it says that the value is computed once. Properties of a class, plain local `val`s, and values read
 * through `this` are not looked at.
 *
 * <noncompliant>
 * val visible = remember(items) { items.filter { it.matches(query) } }
 * </noncompliant>
 *
 * <compliant>
 * val visible = remember(items, query) { items.filter { it.matches(query) } }
 * val currentOnDone by rememberUpdatedState(onDone)
 * val handler = remember(id) { Handler(id) { currentOnDone() } }
 * </compliant>
 */
class NoMissingRememberKeys(config: Config) :
    Rule(
        config,
        "A remember calculation that reads a value which is not among its keys keeps a stale result " +
            "when that value changes.",
    ),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.valueArguments.size < MIN_KEYED_ARGUMENTS) return
        val missing = analyzeWithSession(expression) { unkeyedInputs(expression) }.ifEmpty { return }
        val names = missing.joinToString(separator = ", ") { "`$it`" }
        report(
            Finding(
                entity = Entity.from(expression),
                message = "The remember calculation reads $names, which no key mentions, so it keeps a stale " +
                    "value when that changes. Add a key for it, or read a callback through rememberUpdatedState",
            ),
        )
    }
}

// The names that the calculation of a keyed `remember` reads without a key that mentions them.
private fun KaSession.unkeyedInputs(call: KtCallExpression): List<String> {
    val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
    val arguments = resolved?.takeIf { it.symbol.fqNameString == REMEMBER_FQ_NAME }?.valueArgumentMapping.orEmpty()
    val (calculations, keys) = arguments.entries.partition { it.value.symbol.name.asString() == CALCULATION }
    val block = calculations.singleOrNull()?.run { KtPsiUtil.safeDeparenthesize(key) } as? KtLambdaExpression
    val keyed = keys.flatMap { variablesIn(it.key) }.toSet()
    val read = block?.takeIf { keys.isNotEmpty() }?.let(::variablesIn).orEmpty()
    return read.asSequence()
        .filter { it !in keyed && isCompositionInput(it, block) }
        .map { it.name.asString() }
        .distinct()
        .toList()
}

private fun KaSession.variablesIn(expression: KtExpression): List<KaVariableSymbol> {
    val names = expression.collectDescendantsOfType<KtNameReferenceExpression>() +
        listOfNotNull(expression as? KtNameReferenceExpression)
    return names.asSequence()
        .mapNotNull { name -> name.references.filterIsInstance<KtReference>().firstOrNull()?.resolveToSymbol() }
        .filterIsInstance<KaVariableSymbol>()
        .toList()
}

// A value that can differ from one composition to the next: a parameter of a function or a lambda around the
// calculation, or a local delegated property declared outside it, which reads its delegate on every use. The
// implicit `it` has no declaration of its own, so the lambda that it belongs to stands in for one.
private fun KaSession.isCompositionInput(variable: KaVariableSymbol, block: KtLambdaExpression?): Boolean {
    val declaration = variable.psi ?: variable.containingDeclaration?.psi
    val isOutside = declaration != null && block?.isAncestor(declaration) == false
    val isDelegate = (declaration as? KtProperty)?.let { it.isLocal && it.hasDelegate() && !isUpdatedState(it) } == true
    return isOutside && (variable is KaValueParameterSymbol || isDelegate)
}

// `val current by rememberUpdatedState(value)` always reads the latest value, which is what it is for.
private fun KaSession.isUpdatedState(property: KtProperty): Boolean {
    val delegate = property.delegateExpression?.let(KtPsiUtil::safeDeparenthesize)
    val call = (delegate as? KtQualifiedExpression)?.selectorExpression ?: delegate
    return (call as? KtCallExpression)?.let { resolvedFunction(it) }?.fqNameString == UPDATED_STATE_FQ_NAME
}

// One key and the calculation.
private const val MIN_KEYED_ARGUMENTS = 2

private const val CALCULATION = "calculation"

private const val REMEMBER_FQ_NAME = "androidx.compose.runtime.remember"

private const val UPDATED_STATE_FQ_NAME = "androidx.compose.runtime.rememberUpdatedState"
