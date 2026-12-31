package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.contracts.description.KaContractCallsInPlaceContractEffectDeclaration
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.idea.references.KtReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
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
 *   no key. That is why a callback read through `rememberUpdatedState` needs none. A lambda passed to
 *   an inline function, such as `filter { }`, runs as part of the calculation, and so does one that is
 *   called where it is written, as in `{ query }()`. So does one that a function takes as a function
 *   and turns into a `String` or a number, as `joinToString { }` does, one for a parameter that the
 *   function's contract calls in place, one for an array constructor, and one for `sortedWith`,
 *   `sortWith`, `maxWith`, `maxWithOrNull`, `minWith`, `minWithOrNull`, `removeAll`, `removeIf`, or
 *   `retainAll`. A getter runs as part of the calculation when the calculation reads its property, as
 *   in `object { val text get() = query }.text`, directly or through another getter. Assigning to the
 *   property is not a read, and neither is a reference to it such as `shown::text`, unless it is called
 *   where it stands, as in `(shown::text).get()`. The initializers of a class that the calculation
 *   declares run as part of it when the calculation makes one itself, or an object or a class that
 *   extends it.
 *
 * A key mentions a value when the value's name appears anywhere in the key, so
 * `remember(user.id) { user.name }` is not reported. A `remember` without keys is not reported either:
 * it says that the value is computed once. Properties of a class, plain local `val`s, and values read
 * through `this` are not looked at.
 *
 * Where a lambda runs is judged by the function that takes it, which has two limits. A read is missed
 * in a lambda that the calculation keeps in a local `val` and calls itself, and in a lazy sequence
 * that it runs itself, as in `asSequence().filter { }.toList()`. A read is reported although the
 * lambda runs later when an inline function wraps the lambda, as `compareBy { }` does, or when a
 * function keeps it and returns a `String` or a number.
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
    return names.mapNotNull { name ->
        val symbol = name.references.filterIsInstance<KtReference>().firstOrNull()?.resolveToSymbol()
        (symbol as? KaVariableSymbol)?.let { name to it }
    }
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
    val isReadDelegate = isDelegate && block != null && !name.isWrittenOrNamed &&
        runsWithCalculation(name, block, emptySet())
    return isOutside && (isParameter || isReadDelegate)
}

// `{ (key, value) -> }`
private val PsiElement.isDestructuredParameter: Boolean
    get() = this is KtDestructuringDeclarationEntry && (parent as? KtDestructuringDeclaration)?.parent is KtParameter

// `query = ""` and `holder.text = ""` write the property, and `holder::text` only names it. `+=` reads it first, and
// so does a reference that is called where it stands.
private val KtNameReferenceExpression.isWrittenOrNamed: Boolean
    get() {
        val target = (parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == this } ?: this
        val assignment = target.parent as? KtBinaryExpression
        val isWritten = assignment?.operationToken == KtTokens.EQ && assignment.left == target
        val reference = (parent as? KtCallableReferenceExpression)?.takeIf { it.callableReference == this }
        return isWritten || reference?.isCalledWhereItStands == false
    }

// `(holder::text)()`, `(holder::text).get()` and `holder::text.invoke()`. A reference that is kept in a variable and
// called from there is not followed.
private val KtCallableReferenceExpression.isCalledWhereItStands: Boolean
    get() {
        val written = getOutermostParenthesizerOrThis()
        val member = (written.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == written }
        val called = (member?.selectorExpression as? KtCallExpression)?.calleeExpression as? KtNameReferenceExpression
        val isCalledByName = called?.getReferencedName() in REFERENCE_CALLS
        return isCalledByName || (written.parent as? KtCallExpression)?.calleeExpression == written
    }

// A delegated property reads its delegate on every use, so a lambda that is kept and called later sees the new
// value. A read is an input only when it runs with the calculation. What decides that is the nearest thing around
// the code that runs at a time of its own: a lambda or a function runs where it is called, a getter where its
// property is read, and the initializers of a class that the block declares where one is made. Code with none of
// these around it runs with the block. `seen` holds the getters and classes already asked about, so that getters
// which read each other and a class that makes more of itself come to an end.
private fun KaSession.runsWithCalculation(code: PsiElement, block: KtLambdaExpression, seen: Set<PsiElement>): Boolean {
    val around = code.parents.takeWhile { it != block.functionLiteral }
        .firstOrNull { it is KtFunction || it is KtPropertyAccessor || it is KtClass }
    return when (around) {
        in seen -> false
        is KtPropertyAccessor -> isReadByCalculation(around, block, seen + around)
        is KtClass -> isMadeByCalculation(around, block, seen + around)
        is KtFunction -> isCalledInPlace(around) && runsWithCalculation(around, block, seen)
        else -> true
    }
}

// The getter of a property runs when the property is read. In an object that the calculation makes and hands on,
// that is later, so what the getter reads is no input. It is one when the calculation reads the property itself, as
// in `object { val text get() = query }.text.length`, also through another getter that it reads. Assigning to the
// property runs its setter only, and `holder::text` runs nothing.
private fun KaSession.isReadByCalculation(
    accessor: KtPropertyAccessor,
    block: KtLambdaExpression,
    seen: Set<PsiElement>,
): Boolean {
    val property = accessor.property.takeIf { accessor.isGetter }
    val reads = block.collectDescendantsOfType<KtNameReferenceExpression> { it.getReferencedName() == property?.name }
    return reads.any { read ->
        val isOutside = property?.isAncestor(read) == false && !read.isWrittenOrNamed
        isOutside && readsProperty(read, property) && runsWithCalculation(read, block, seen)
    }
}

// A name reads the property when it stands for it. For a property of an object that overrides one, it also does
// when it stands for the overridden one and is read from that object: written there, or held in a local `val`, as
// in `val shown: Label = object : Label { override val text get() = query }` with `shown.text`.
private fun KaSession.readsProperty(read: KtNameReferenceExpression, property: KtProperty?): Boolean {
    val named = resolvedVariable(read)
    val receiver = (read.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == read }?.receiverExpression
        ?: (read.parent as? KtCallableReferenceExpression)?.receiverExpression
    val literal = (property?.containingClassOrObject as? KtObjectDeclaration)?.parent as? KtObjectLiteralExpression
    val isFromObject = literal != null && receiver?.let { definitionOf(it) } == literal
    val overridden = (property?.symbol as? KaCallableSymbol)?.takeIf { isFromObject }?.allOverriddenSymbols.orEmpty()
    return property != null && (named?.psi == property || overridden.any { it == named })
}

// `class Shown { val length = query.length }` reads `query` when a `Shown` is made, not where the class is declared.
// `Shown().length` in the block makes one with the calculation, and `{ Shown().length }` makes one later. A
// reference such as `::Shown` is taken to be called where it stands. Making an object or a class that extends
// `Shown` makes a `Shown` too, whichever constructor it calls and whether or not it names one.
private fun KaSession.isMadeByCalculation(made: KtClass, block: KtLambdaExpression, seen: Set<PsiElement>): Boolean {
    val calls = block
        .collectDescendantsOfType<KtCallExpression> { call ->
            (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() == made.name
        }
        .filter { (resolvedFunctionCall(it)?.symbol as? KaConstructorSymbol)?.returnType?.expandedSymbol?.psi == made }
    val references = block
        .collectDescendantsOfType<KtCallableReferenceExpression> { reference ->
            reference.callableReference.getReferencedName() == made.name
        }
        .filter { (resolvedCallable(it) as? KaConstructorSymbol)?.returnType?.expandedSymbol?.psi == made }
    val heirs = block.collectDescendantsOfType<KtClassOrObject> { heir ->
        heir.superTypeListEntries.any { it.typeReference?.type?.expandedSymbol?.psi == made }
    }
    // An object that extends the class is made where it is written, and a class that extends it where that one is.
    return (calls + references).any { runsWithCalculation(it, block, seen) } ||
        heirs.any { heir ->
            (heir as? KtClass)?.let { it !in seen && isMadeByCalculation(it, block, seen + it) }
                ?: runsWithCalculation(heir, block, seen)
        }
}

// A lambda passed to an inline function runs inside that call, as the ones for `filter`, `map` and `let` do. One
// that another function declares as a function has been called by the time that function returns when the result is
// a `String` or a number, as it is for `joinToString`: nothing in the result can call it later. A `Boolean` proves
// less, since that is also what a function that only keeps the lambda gives, as `add { }` does. Such a lambda, any
// other one, a local function, and an anonymous function can all be called later, unless the function is known to
// run its lambda at once.
private fun KaSession.isCalledInPlace(function: KtFunction): Boolean {
    val lambda = (function as? KtFunctionLiteral)?.parent as? KtLambdaExpression
    val (call, argument) = lambda?.argumentCall() ?: return lambda?.isCalledWhereWritten() == true
    val resolved = resolvedFunctionCall(call)
    val mapping = resolved?.valueArgumentMapping.orEmpty()
    val parameter = argument.getArgumentExpression()?.let { mapping[it] }?.symbol
    val isInline = (resolved?.symbol as? KaNamedFunctionSymbol)?.isInline == true
    val isInlined = isInline && parameter?.isNoinline == false
    val isCalledForValue = resolved?.run { symbol.returnType.fqNameString } in PLAIN_VALUE_FQ_NAMES &&
        parameter?.returnType is KaFunctionType
    val isRunAtOnce = resolved?.run { runsAtOnce(symbol) || callsInPlace(symbol, parameter) } == true
    return isInlined || isCalledForValue || isRunAtOnce
}

// An array constructor fills the array with its lambda before it returns, and so does each of the standard functions
// named below with the lambda that it takes, which is a comparator for most of them and not a function type.
// `removeIf` is a member, so the one that a collection class overrides it with counts too.
private fun KaSession.runsAtOnce(callee: KaFunctionSymbol): Boolean {
    val isArray = callee is KaConstructorSymbol && callee.returnType.fqNameString in ARRAY_FQ_NAMES
    return isArray || matchesOrOverrides(callee, RUN_AT_ONCE_FQ_NAMES)
}

// `contract { callsInPlace(block) }` promises that the function calls `block` before it returns and never after. A
// class that inherits the function from a generic class has parameters of its own for it, as `StringRunner` has for
// `fun <R> execute(block: (X) -> R)` of `Runner<X>`. The contract names the parameter of the declaration, so that
// one is looked up by its position.
@OptIn(KaExperimentalApi::class)
private fun KaSession.callsInPlace(callee: KaFunctionSymbol, parameter: KaValueParameterSymbol?): Boolean {
    val declared = callee.fakeOverrideOriginal as? KaNamedFunctionSymbol
    val named = declared?.run { valueParameters.getOrNull(callee.valueParameters.indexOf(parameter)) }
    val effects = declared?.contractEffects.orEmpty()
        .filterIsInstance<KaContractCallsInPlaceContractEffectDeclaration>()
    return named != null && effects.any { it.valueParameterReference.symbol == named }
}

// `{ query }()`
private fun KtLambdaExpression.isCalledWhereWritten(): Boolean {
    val outer = generateSequence<KtExpression>(this) { it.outerValueWrapper() }.lastOrNull() ?: this
    return (outer.parent as? KtCallExpression)?.calleeExpression == outer
}

// One key and the calculation.
private const val MIN_KEYED_ARGUMENTS = 2

private const val CALCULATION = "calculation"

private const val REMEMBER_FQ_NAME = "androidx.compose.runtime.remember"

private val ARRAY_FQ_NAMES = setOf(
    "kotlin.Array",
    "kotlin.BooleanArray",
    "kotlin.ByteArray",
    "kotlin.CharArray",
    "kotlin.DoubleArray",
    "kotlin.FloatArray",
    "kotlin.IntArray",
    "kotlin.LongArray",
    "kotlin.ShortArray",
)

// Standard functions that are not inline and still call their lambda before they return. `sortedWith` on a sequence
// is not one of them: it sorts when the sequence is run.
private val RUN_AT_ONCE_FQ_NAMES = setOf(
    "java.util.Collection.removeIf",
    "kotlin.collections.MutableCollection.removeIf",
    "kotlin.collections.maxWith",
    "kotlin.collections.maxWithOrNull",
    "kotlin.collections.minWith",
    "kotlin.collections.minWithOrNull",
    "kotlin.collections.removeAll",
    "kotlin.collections.retainAll",
    "kotlin.collections.sortWith",
    "kotlin.collections.sortedWith",
    "kotlin.sequences.maxWith",
    "kotlin.sequences.maxWithOrNull",
    "kotlin.sequences.minWith",
    "kotlin.sequences.minWithOrNull",
    "kotlin.text.maxWith",
    "kotlin.text.maxWithOrNull",
    "kotlin.text.minWith",
    "kotlin.text.minWithOrNull",
)

// What calls a reference to a property: `KProperty0.get` and the like, and `invoke`.
private val REFERENCE_CALLS = setOf("get", "invoke")

// Types whose values cannot hold a lambda to call later.
private val PLAIN_VALUE_FQ_NAMES = setOf(
    "kotlin.String",
    "kotlin.Byte",
    "kotlin.Short",
    "kotlin.Int",
    "kotlin.Long",
    "kotlin.Float",
    "kotlin.Double",
)
