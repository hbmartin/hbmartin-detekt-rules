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
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtValueArgumentName
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject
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
 *   no key. That is why a callback read through `rememberUpdatedState` needs none. A lambda or
 *   anonymous function passed to an inline function's function-typed parameter, such as `filter { }`,
 *   runs as part of the calculation, and so does one that is called where it is written, as in
 *   `{ query }()`. So does one that a function takes as a function and turns into a `String` or a
 *   number, as `joinToString { }` does, one for a parameter that the function's contract calls in
 *   place, one for an array constructor, and one for `sortedWith`, `sortWith`, `maxWith`,
 *   `maxWithOrNull`, `minWith`, `minWithOrNull`, `removeAll`, `removeIf`, or `retainAll`. A getter runs
 *   as part of the calculation when the calculation reads its property, as in
 *   `object { val text get() = query }.text`, directly, through another getter, or through a property
 *   reference that it invokes in place such as `(shown::text).get()` or `map(Shown::text)`. A setter
 *   runs when the calculation writes or mutates its property. Assigning to a property is not a read,
 *   and neither is an uninvoked reference such as `shown::text`. The constructors and initializers of a
 *   class that the calculation declares run as part of it when the calculation makes one itself,
 *   extends it with an object or a class, or passes its constructor reference to an in-place call.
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
 * function keeps it and returns a `String` or a number. A read through a supertype or interface on a
 * local object or class is matched when the receiver points back to that object or class, not through
 * implicit receivers such as `with(shown) { text }`.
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
    val reference = (name.parent as? KtCallableReferenceExpression)?.takeIf { it.callableReference == name }
    val isRead = isDelegate && if (reference != null) isCalledInPlace(reference) else !name.isWriteOnly
    val isReadDelegate = isRead && block != null && runsWithCalculation(reference ?: name, block, emptySet())
    return isOutside && (isParameter || isReadDelegate)
}

// `{ (key, value) -> }`
private val PsiElement.isDestructuredParameter: Boolean
    get() = this is KtDestructuringDeclarationEntry && (parent as? KtDestructuringDeclaration)?.parent is KtParameter

// `query = ""` and `holder.text = ""` write the property without reading it. `+=` and `++` read it first.
private val KtNameReferenceExpression.isWriteOnly: Boolean
    get() {
        val target = (parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == this } ?: this
        val assignment = target.parent as? KtBinaryExpression
        return assignment?.operationToken == KtTokens.EQ && assignment.left == target
    }

// `holder.text = ""`, `holder.text += "!"`, and `holder.count++` invoke the setter.
private val KtNameReferenceExpression.isMutated: Boolean
    get() {
        val target = (parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == this } ?: this
        val binary = target.parent as? KtBinaryExpression
        val isAssignment = binary != null && binary.left == target &&
            (binary.operationToken == KtTokens.EQ || binary.operationToken in KtTokens.AUGMENTED_ASSIGNMENTS)
        val unary = target.parent as? KtUnaryExpression
        val isIncrement = unary != null && unary.baseExpression == target &&
            (unary.operationToken == KtTokens.PLUSPLUS || unary.operationToken == KtTokens.MINUSMINUS)
        return isAssignment || isIncrement
    }

private val KtFunction.callableValue: KtExpression?
    get() = valueExpression.takeIf { isFunctionValue }

// Code in the block runs with the calculation when it stands in the block itself, in lambdas or anonymous functions
// that are called in place, in property accessors that the calculation triggers, or in the constructors and
// initializers of a class that the calculation makes. Walking stops at the nearest enclosing boundary and transfers
// the check to that boundary's access or construction sites, using `visited` to break cycles.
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
                around.callableValue?.let(::isCalledInPlace) != true
            }

            else -> {
                false
            }
        }
    } ?: return true
    return when {
        boundary in visited -> false
        boundary is KtPropertyAccessor -> isAccessorRunByCalculation(boundary, block, visited + boundary)
        boundary is KtParameter || boundary is KtConstructor<*> -> isConstructorRun(boundary, block, visited + boundary)
        boundary is KtClass -> isMadeByCalculation(boundary, block, visited + boundary)
        else -> false
    }
}

// A getter runs when its property is read (directly, via compound assignment, or through an immediately invoked or
// in-place property reference); a setter runs when its property is written (via `=`, `+=`, `++`/`--`, or `.set()`).
private fun KaSession.isAccessorRunByCalculation(
    accessor: KtPropertyAccessor,
    block: KtLambdaExpression,
    visited: Set<PsiElement>,
): Boolean {
    val property = accessor.property
    val accesses = block.collectDescendantsOfType<KtNameReferenceExpression> { it.getReferencedName() == property.name }
    return accesses.any { access ->
        val reference = (access.parent as? KtCallableReferenceExpression)?.takeIf { it.callableReference == access }
        val isTrigger = when {
            reference != null && accessor.isGetter -> isCalledInPlace(reference)
            reference != null -> isCalledWhereWritten(reference, PROPERTY_SET_FQ_NAMES)
            accessor.isGetter -> !access.isWriteOnly
            else -> access.isMutated
        }
        val isOutsideTrigger = !accessor.isAncestor(access) && isTrigger
        isOutsideTrigger && accessesProperty(access, reference, property) &&
            runsWithCalculation(reference ?: access, block, visited)
    }
}

// A name accesses the property when it stands for it directly. For an overriding property on a local class or
// anonymous object, it also matches when the access resolves to an overridden declaration (including substitution
// fake overrides from generic supertypes) on a receiver whose origin creates an instance of that declaring type.
private fun KaSession.accessesProperty(
    access: KtNameReferenceExpression,
    reference: KtCallableReferenceExpression?,
    property: KtProperty,
): Boolean {
    val named = if (reference != null) resolvedCallable(reference) else resolvedVariable(access)
    if (named?.psi == property) return true
    val owner = property.containingClassOrObject
    val receiver = reference?.receiverExpression
        ?: (access.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression == access }?.receiverExpression
    val isFromOwner = owner != null && receiver != null &&
        receiverOrigin(receiver).expressionType?.expandedSymbol?.psi == owner
    val target = named?.fakeOverrideOriginal
    val overridden = (property.symbol as? KaCallableSymbol)?.takeIf { isFromOwner }?.allOverriddenSymbols.orEmpty()
    return target != null && overridden.any { it.fakeOverrideOriginal == target }
}

// Follows local `val`s, null checks (`!!`, `?: return`), and unsafe casts (`as Label`) to the expression that
// created the value, so `val b: Label = a; (b!! as Label).text` still points back to the object or class made there.
private tailrec fun KaSession.receiverOrigin(
    expression: KtExpression,
    visited: Set<KtExpression> = emptySet(),
): KtExpression {
    val plain = withoutNullChecks(expression)
    val isUnsafeCast = plain is KtBinaryExpressionWithTypeRHS &&
        plain.operationReference.getReferencedNameElementType() == KtTokens.AS_KEYWORD
    val next = if (isUnsafeCast) plain.left else definitionOf(plain).takeIf { it != plain }
    return if (next == null || next in visited) plain else receiverOrigin(next, visited + plain)
}

// A lambda, anonymous function, or callable reference passed to an inline function's function-typed parameter runs
// inside that call, as the ones for `filter`, `map`, and `let` do. One that another function declares as a function
// has been called by the time that function returns when the result is a `String` or a number, as it is for
// `joinToString`: nothing in the result can call it later. A `Boolean` proves less, since that is also what a
// function that only keeps the lambda gives, as `add { }` does. Otherwise it runs in place only when invoked where
// written or passed to a function known to run its callback before returning.
internal fun KaSession.isCalledInPlace(expression: KtExpression): Boolean {
    val (call, argument) = expression.argumentCall()
        ?: return isCalledWhereWritten(expression, PROPERTY_GET_FQ_NAMES)
    val resolved = resolvedFunctionCall(call)
    val mapping = resolved?.valueArgumentMapping.orEmpty()
    val parameter = argument.getArgumentExpression()?.let { mapping[it] }?.symbol
    val isInline = (resolved?.symbol as? KaNamedFunctionSymbol)?.isInline == true
    val isFunctionParam = parameter?.returnType is KaFunctionType
    val isInlined = isInline && parameter?.isNoinline == false && isFunctionParam
    val isCalledForValue = resolved?.run { symbol.returnType.fqNameString } in PLAIN_VALUE_FQ_NAMES && isFunctionParam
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

// `{ query }()`, `(::Shown)()`, `(shown::text)()`, `(shown::text).invoke()`, `(shown::text).get()`, or `.set(...)`.
private fun KaSession.isCalledWhereWritten(callable: KtExpression, memberFqNames: Set<String>): Boolean {
    val outer = generateSequence(callable) { it.outerValueWrapper() }.lastOrNull() ?: callable
    val isDirectCall = memberFqNames == PROPERTY_GET_FQ_NAMES &&
        (outer.parent as? KtCallExpression)?.calleeExpression == outer
    val memberCall = (outer.parent as? KtQualifiedExpression)
        ?.takeIf { it.receiverExpression == outer }
        ?.selectorExpression as? KtCallExpression
    val callee = memberCall?.let { resolvedFunctionCall(it)?.symbol }
    val isInvoke = memberFqNames == PROPERTY_GET_FQ_NAMES &&
        (callee as? KaNamedFunctionSymbol)?.run { isOperator && name.asString() == INVOKE_NAME } == true
    val isMemberAccess = callee != null && matchesOrOverrides(callee, memberFqNames)
    return isDirectCall || isInvoke || isMemberAccess
}

// One key and the calculation.
private const val MIN_KEYED_ARGUMENTS = 2

private const val CALCULATION = "calculation"

private const val INVOKE_NAME = "invoke"

private const val REMEMBER_FQ_NAME = "androidx.compose.runtime.remember"

private val PROPERTY_GET_FQ_NAMES = setOf(
    "kotlin.reflect.KProperty0.get",
    "kotlin.reflect.KProperty1.get",
    "kotlin.reflect.KProperty2.get",
)

private val PROPERTY_SET_FQ_NAMES = setOf(
    "kotlin.reflect.KMutableProperty0.set",
    "kotlin.reflect.KMutableProperty1.set",
    "kotlin.reflect.KMutableProperty2.set",
)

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
