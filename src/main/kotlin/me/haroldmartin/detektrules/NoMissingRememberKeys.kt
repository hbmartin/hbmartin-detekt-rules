package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtValueArgumentName
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject
import org.jetbrains.kotlin.psi.psiUtil.getOutermostParenthesizerOrThis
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
 * - a parameter of a function or a lambda around the call, including the names that a lambda
 *   destructures its parameter into. Wherever the calculation uses it, it keeps the value that the
 *   parameter had when the calculation ran;
 * - a local delegated property such as `var query by remember { mutableStateOf("") }`, when the
 *   calculation itself reads it. A delegated property reads its state on every use, so a lambda or a
 *   property getter that the calculation hands out and that runs later sees the current value and needs
 *   no key. That is why a callback read through `rememberUpdatedState` needs none. A lambda runs as
 *   part of the calculation when it is invoked where it is written, passed to an ordinary inline
 *   function parameter, or called in place by a contract. The rule also recognizes direct invocation
 *   in a simple helper body, array initializers, and eager standard library callbacks such as
 *   `joinToString { }` and `Regex.replace`. A comparator selector counts when an eager consumer,
 *   such as `sortedWith(compareBy { … })`, uses it during the calculation. A getter runs when the
 *   calculation reads its property, as in `object { val text get() = query }.text`, directly or
 *   through another getter. Assigning to the property is not a read, and neither is a reference to it
 *   such as `shown::text`, unless it is called where it stands, as in `(shown::text).get()`. The
 *   constructors and initializers of a class that the calculation declares run as part of it when the
 *   calculation makes one itself, extends it with an object or a class, or calls its constructor through
 *   a reference: where the reference stands, in a call that it is passed to, or through a local `val`
 *   that holds it, as in `val make = ::Shown` with `make()`.
 *
 * A key mentions a value when the value's name appears anywhere in the key, so
 * `remember(user.id) { user.name }` is not reported. A `remember` without keys is not reported either:
 * it says that the value is computed once. Properties of a class, plain local `val`s, and values read
 * through `this` are not looked at.
 *
 * The rule does not trace lambdas kept in a local `val`, callbacks forwarded between custom helpers,
 * or lazy callbacks to their later invocation, as in `asSequence().filter { }.toList()`.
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
    val resolved = resolvedFunctionCall(call)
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
    return names.mapNotNull { name -> namedVariable(name)?.let { name to it } }
}

// A value that can differ from one composition to the next, declared outside the calculation: a parameter of a
// function or a lambda around it, or a local delegated property that the calculation reads while it runs. The
// implicit `it` has no declaration of its own, so the lambda that it belongs to stands in for one. A name that a
// lambda destructures its parameter into is a local variable to the compiler and a parameter to the reader.
private fun KaSession.isCompositionInput(
    name: KtNameReferenceExpression,
    variable: KaVariableSymbol,
    block: KtLambdaExpression?,
): Boolean {
    val declaration = variable.psi ?: variable.containingDeclaration?.psi
    val isOutside = declaration != null && block?.isAncestor(declaration) == false
    val isParameter = variable is KaValueParameterSymbol || declaration?.isDestructuredParameter == true
    val isDelegate = (declaration as? KtProperty)?.let { it.isLocal && it.hasDelegate() } == true
    val isRead = isDelegate && !isWrittenOrNamed(name)
    val isReadDelegate = isRead && block != null && runsWithCalculation(name, block, emptySet())
    return isOutside && (isParameter || isReadDelegate)
}

// `{ (key, value) -> }`
private val PsiElement.isDestructuredParameter: Boolean
    get() = this is KtDestructuringDeclarationEntry && (parent as? KtDestructuringDeclaration)?.parent is KtParameter

// `query = ""` and `holder.text = ""` write the property, and `holder::text` only names it. `+=` reads it first, and
// so does a reference that is called where it stands.
private fun KaSession.isWrittenOrNamed(name: KtNameReferenceExpression): Boolean {
    val target = (name.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == name } ?: name
    val assignment = target.parent as? KtBinaryExpression
    val isWritten = assignment?.operationToken == KtTokens.EQ && assignment.left == target
    val reference = (name.parent as? KtCallableReferenceExpression)?.takeIf { it.callableReference == name }
    val isOnlyNamed = reference != null && callWhereItStands(reference) == null
    return isWritten || isOnlyNamed
}

// The call in `(holder::text)()`, `(holder::text).get()` and `holder::text.invoke()`: the reference's own `get` or
// `invoke`. An extension of that name is a function that the reference is handed to, which may call it or not. A
// reference that is kept in a variable and called from there is not followed.
private fun KaSession.callWhereItStands(reference: KtCallableReferenceExpression): KtCallExpression? {
    val written = reference.getOutermostParenthesizerOrThis()
    val member = (written.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == written }
    val call = member?.selectorExpression as? KtCallExpression
        ?: (written.parent as? KtCallExpression)?.takeIf { it.calleeExpression == written }
    val called = call?.let { resolvedFunctionCall(it) }?.symbol as? KaNamedFunctionSymbol
    return call?.takeIf { called?.isExtension == false && called.name.asString() in REFERENCE_CALLS }
}

// Code in the block runs with the calculation when it stands in the block itself, in lambdas that are called in
// place, in getters that the calculation reads, or in the constructors and initializers of a class that the
// calculation makes. Walking stops at the nearest enclosing boundary and transfers the check to that boundary's
// read or construction sites, using `visited` to break cycles.
internal fun KaSession.runsWithCalculation(
    code: PsiElement,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val boundary = code.parents.takeWhile { it != block.functionLiteral }.firstOrNull { around ->
        when (around) {
            is KtPropertyAccessor, is KtConstructor<*>, is KtClass -> {
                true
            }

            is KtParameter -> {
                around.parent?.parent is KtConstructor<*> &&
                    around.defaultValue?.isAncestor(code, strict = false) == true
            }

            is KtFunction -> {
                ((around as? KtFunctionLiteral)?.parent as? KtLambdaExpression)?.let(::mayCallInPlace) != true
            }

            else -> {
                false
            }
        }
    }
    return when (boundary) {
        null -> {
            true
        }

        is KtPropertyAccessor -> {
            boundary !in visited && isReadByCalculation(boundary, block, visited + boundary)
        }

        is KtParameter, is KtConstructor<*> -> {
            boundary !in visited && isConstructorRun(boundary, block, visited + boundary)
        }

        is KtClass -> {
            boundary !in visited && isMadeByCalculation(boundary, block, visited + boundary)
        }

        else -> {
            false
        }
    }
}

// The getter of a property runs when the property is read. In an object that the calculation makes and hands on,
// that is later, so what the getter reads is no input. It is one when the calculation reads the property itself, as
// in `object { val text get() = query }.text.length`, also through another getter that it reads. Assigning to the
// property runs its setter only, and `holder::text` runs nothing.
private fun KaSession.isReadByCalculation(
    accessor: KtPropertyAccessor,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val property = accessor.property.takeIf { accessor.isGetter } ?: return false
    val reads = block.collectDescendantsOfType<KtNameReferenceExpression> { it.getReferencedName() == property.name }
    return reads.any { read ->
        val isOutside = !property.isAncestor(read) && !isWrittenOrNamed(read)
        isOutside && readsProperty(read, property) && runsWithCalculation(read, block, visited)
    }
}

// A name reads the property when it stands for it. For a property of an object that overrides one, it also does
// when it stands for the overridden one and is read from that object: written there, or held in a local `val`, as
// in `val shown: Label = object : Label { override val text get() = query }` with `shown.text`. A reference is read
// from the object that it is taken from, as in `shown::text`, or called with, as in `(Label::text).get(shown)`.
private fun KaSession.readsProperty(read: KtNameReferenceExpression, property: KtProperty?): Boolean {
    val named = resolvedVariable(read)
    val reference = (read.parent as? KtCallableReferenceExpression)?.takeIf { it.callableReference == read }
    val holders = listOfNotNull(
        (read.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == read }?.receiverExpression,
        reference?.receiverExpression,
        reference?.let { callWhereItStands(it) }?.valueArguments?.firstOrNull()?.getArgumentExpression(),
    )
    val literal = (property?.containingClassOrObject as? KtObjectDeclaration)?.parent as? KtObjectLiteralExpression
    val isFromObject = literal != null && holders.any { definitionOf(it) == literal }
    val overridden = (property?.symbol as? KaCallableSymbol)?.takeIf { isFromObject }?.allOverriddenSymbols.orEmpty()
    return property != null && (named?.psi == property || overridden.any { it == named })
}

// One key and the calculation.
private const val MIN_KEYED_ARGUMENTS = 2

private const val CALCULATION = "calculation"

private const val REMEMBER_FQ_NAME = "androidx.compose.runtime.remember"

// The members that call a reference to a property: `KProperty0.get` and the like, and `invoke`.
private val REFERENCE_CALLS = setOf("get", "invoke")
