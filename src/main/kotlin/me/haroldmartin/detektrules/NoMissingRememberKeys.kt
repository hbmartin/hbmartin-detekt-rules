package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtValueArgumentName
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * Reports a Compose `remember(keys) { ... }` whose calculation reads a value that can change between
 * compositions and that none of its keys mentions. `remember` runs the calculation again only when a
 * key changes, so the remembered value goes on using the old input. Add the value as a key, or, for a
 * callback that should not restart the calculation, read it through `rememberUpdatedState`.
 *
 * Two kinds of value count:
 *
 * - a parameter of a function or a lambda around the call (including destructured lambda parameters).
 *   Wherever the calculation uses it, it keeps the value that the parameter had when the calculation
 *   ran;
 * - a local delegated property such as `var query by remember { mutableStateOf("") }`, when the
 *   calculation itself reads it. A delegated property reads its state on every use, so a lambda or
 *   property getter that the calculation hands out and that runs later sees the current value and
 *   needs no key. That is why a callback read through `rememberUpdatedState` needs none. A lambda
 *   passed to an inline function, such as `filter { }` or `sortedBy { }`, runs as part of the
 *   calculation. Assigning to the property is not a read.
 *
 * A key mentions a value when the value's name appears anywhere in the key, so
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
 * val onSubmit = remember(viewModel) { { viewModel.submit(query) } }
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
    val keyed = keys.flatMap { key -> variablesIn(key.key).map { (_, variable) -> variable } }.toSet()
    val read = block?.takeIf { keys.isNotEmpty() }?.let(::variablesIn).orEmpty()
    return read.asSequence()
        .filter { (name, variable) -> variable !in keyed && isCompositionInput(name, variable, block) }
        .map { (_, variable) -> variable.name.asString() }
        .distinct()
        .toList()
}

// Each name in the expression that stands for a variable, with that variable. The label of a named argument, as in
// `make(value = id)`, names a parameter of the function that is called and reads nothing.
private fun KaSession.variablesIn(expression: KtExpression): List<Pair<KtNameReferenceExpression, KaVariableSymbol>> {
    val names = expression.collectDescendantsOfType<KtNameReferenceExpression> { it.parent !is KtValueArgumentName } +
        listOfNotNull(expression as? KtNameReferenceExpression)
    return names.mapNotNull { name ->
        val symbol = name.references.filterIsInstance<KtReference>().firstOrNull()?.resolveToSymbol()
        (symbol as? KaVariableSymbol)?.let { name to it }
    }
}

// A value that can differ from one composition to the next, declared outside the calculation: a parameter of a
// function or a lambda around it (including destructured lambda parameters), or a local delegated property that the
// calculation reads while it runs. The implicit `it` has no declaration of its own, so the lambda stands in for one.
private fun KaSession.isCompositionInput(
    name: KtNameReferenceExpression,
    variable: KaVariableSymbol,
    block: KtLambdaExpression?,
): Boolean {
    val declaration = variable.psi ?: variable.containingDeclaration?.psi
    val isOutside = declaration != null && block?.isAncestor(declaration) == false
    val isParameter = variable is KaValueParameterSymbol || declaration?.isDestructuredParameter == true
    val isDelegate = (declaration as? KtProperty)?.let { it.isLocal && it.hasDelegate() } == true
    val isReadDelegate = isDelegate && block != null && isReadInPlace(name, block)
    return isOutside && (isParameter || isReadDelegate)
}

private val PsiElement.isDestructuredParameter: Boolean
    get() = this is KtDestructuringDeclarationEntry && (parent as? KtDestructuringDeclaration)?.parent is KtParameter

// A delegated property reads its delegate on every use, so a lambda or property getter that is kept and called later
// sees the new value. A read is an input only when it runs with the calculation: written straight in the block, or
// inside lambdas that are called in place. Assigning to the property reads nothing.
private fun KaSession.isReadInPlace(name: KtNameReferenceExpression, block: KtLambdaExpression): Boolean {
    val isAssigned = (name.parent as? KtBinaryExpression)?.let { it.operationToken == KtTokens.EQ && it.left == name }
    val enclosing = name.parents.takeWhile { it != block.functionLiteral }
        .filter { it is KtFunction || it is KtPropertyAccessor }
    return isAssigned != true && enclosing.all { it is KtFunction && isCalledInPlace(it) }
}

// A lambda passed to an inline function runs inside that call, as the ones for `filter`, `map`, `sortedBy`, and `let`
// do. Any `noinline` lambda, non-inline lambda, local function, or property accessor can be kept and called later.
private fun KaSession.isCalledInPlace(function: KtFunction): Boolean {
    val lambda = (function as? KtFunctionLiteral)?.parent as? KtLambdaExpression
    val (call, argument) = lambda?.argumentCall() ?: return false
    val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
    val mapping = resolved?.takeIf { (it.symbol as? KaNamedFunctionSymbol)?.isInline == true }?.valueArgumentMapping
    val parameter = argument.getArgumentExpression()?.let { mapping?.get(it) }
    return parameter?.run { !symbol.isNoinline } == true
}

// One key and the calculation.
private const val MIN_KEYED_ARGUMENTS = 2

private const val CALCULATION = "calculation"

private const val REMEMBER_FQ_NAME = "androidx.compose.runtime.remember"
