@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.KaImplicitReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.KaSmartCastedReceiverValue
import org.jetbrains.kotlin.analysis.api.resolution.calls
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaBackingFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaReceiverParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtContainerNode
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtEscapeStringTemplateEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.ValueArgument
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf
import org.jetbrains.kotlin.resolution.KtResolvableCall
import java.util.IdentityHashMap

// One description per expression supplies both its result ownership and its possible value sources.
internal class CollectionValueFlow(val session: KaSession) {
    sealed interface ValueOrigin {
        data class Expression(val expression: KtExpression) : ValueOrigin

        data class ImplicitReceiver(val owner: KaSymbol) : ValueOrigin

        data class Read(val property: KtProperty) : ValueOrigin

        data object Unknown : ValueOrigin
    }

    private val assignments = PropertyAssignments(session)

    // Private memo caches for one file visit, the one place rule code may hold mutable collections.
    @Suppress("AvoidMutableCollections")
    private val receiverSharing = IdentityHashMap<KtExpression, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val identitySelectors = IdentityHashMap<KtExpression, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val resultExpressionsCache = IdentityHashMap<KtDeclarationWithBody, List<KtExpression>>()

    @Suppress("AvoidMutableCollections")
    private val lambdaResultsCache = IdentityHashMap<KtCallExpression, List<KtExpression>>()

    @Suppress("AvoidMutableCollections")
    private val yieldsResultCache = IdentityHashMap<ValueArgument, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val implicitReceivers = IdentityHashMap<KtExpression, KaSymbol?>()

    @Suppress("AvoidMutableCollections")
    private val lazyDelegates = IdentityHashMap<KtProperty, KtExpression?>()

    @Suppress("AvoidMutableCollections")
    private val returnsByRoot = IdentityHashMap<KtDeclaration, Map<PsiElement, List<KtExpression>>>()

    @Suppress("AvoidMutableCollections")
    private val returnedTargets = IdentityHashMap<KtExpression, Set<KaSymbol>>()

    @Suppress("AvoidMutableCollections")
    private val getterReturnsField = IdentityHashMap<KtPropertyAccessor, Boolean>()

    enum class Kind { LEAF, WRAPPER, CAST, BRANCHES, SELECTOR, VIEW, COPY, CALLBACK, OPAQUE, NO_VALUE }

    // Children give result ownership in the PSI. Sources give the possible values for coverage.
    // For example, an empty fold can yield its seed even though the seed is an independent argument.
    class Result(
        val kind: Kind,
        val children: List<KtExpression> = emptyList(),
        val sources: List<ValueOrigin> = children.map(ValueOrigin::Expression),
    ) {
        private val childSet: Set<KtExpression>? = if (children.size > CHILD_SET_THRESHOLD) children.toSet() else null

        fun ownsChild(expression: KtExpression): Boolean =
            if (childSet != null) expression in childSet else expression in children

        // A seed or singleton can supply a signature position when the callback is skipped.
        // It remains an independent argument when selecting the producer of the call result.
        fun signatureSources(): List<KtExpression> = if (kind == Kind.CALLBACK) {
            (children + sources.mapNotNull { (it as? ValueOrigin.Expression)?.expression }).distinct()
        } else {
            children
        }
    }

    @Suppress("AvoidMutableCollections")
    private val relationships = IdentityHashMap<KtExpression, Result>()

    val relationshipCount: Int get() = relationships.size

    fun result(expression: KtExpression): Result = relationships.getOrPut(expression) { describe(expression) }

    // This selector's result is its receiver, or a view backed by it, so the two are one collection.
    fun sharesReceiver(expression: KtExpression): Boolean =
        receiverSharing.getOrPut(expression) { session.computeReceiverSharing(expression, this) }

    // This selector returns its receiver itself (not a view such as `keys` or `subList`).
    fun isIdentityReceiverSelector(expression: KtExpression): Boolean =
        identitySelectors.getOrPut(expression) { session.computeIdentitySelector(expression, this) }

    // Look up the enclosing construct, then use its one description to decide if it owns this result.
    fun enclosingResult(expression: KtExpression): KtExpression? {
        val owner = when (val parent = expression.parent) {
            is KtContainerNode, is KtWhenEntry, is KtCatchClause -> parent.parent as? KtExpression
            is KtFunction, is KtReturnExpression -> lambdaResultCall(expression, parent)
            is KtValueArgument -> expression.argumentCall()?.first
            is KtExpression -> parent
            else -> null
        }
        return owner?.takeIf { result(it).ownsChild(expression) }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun describe(expression: KtExpression): Result = when (expression) {
        is KtParenthesizedExpression, is KtAnnotatedExpression, is KtLabeledExpression -> unwrap(expression)
        is KtBinaryExpressionWithTypeRHS -> Result(Kind.CAST, listOf(expression.left))
        is KtPostfixExpression -> postfix(expression)
        is KtBlockExpression -> wrapper(expression.statements.lastOrNull())
        is KtBinaryExpression -> binary(expression)
        is KtIfExpression -> branches(listOfNotNull(expression.then, expression.`else`))
        is KtWhenExpression -> branches(expression.entries.mapNotNull { it.expression })
        is KtTryExpression -> branches(tryResults(expression))
        is KtQualifiedExpression -> qualified(expression)
        is KtCallExpression -> callResult(expression)
        else -> Result(Kind.LEAF)
    }

    private fun unwrap(expression: KtExpression): Result =
        wrapper(KtPsiUtil.deparenthesizeOnce(expression)?.takeUnless { it == expression })

    private fun postfix(expression: KtPostfixExpression): Result =
        wrapper(expression.baseExpression?.takeIf { expression.operationToken == KtTokens.EXCLEXCL })

    private fun binary(expression: KtBinaryExpression): Result = if (expression.operationToken == KtTokens.ELVIS) {
        branches(listOfNotNull(expression.left, expression.right))
    } else {
        Result(Kind.LEAF)
    }

    private fun tryResults(expression: KtTryExpression): List<KtExpression> =
        listOf(expression.tryBlock) + expression.catchClauses.mapNotNull { it.catchBody }

    private fun wrapper(child: KtExpression?): Result = Result(Kind.WRAPPER, listOfNotNull(child))

    private fun branches(children: List<KtExpression>): Result {
        val sources = children.filterNot(::isNothingExpression).map(ValueOrigin::Expression)
        return Result(if (sources.isEmpty()) Kind.NO_VALUE else Kind.BRANCHES, children, sources)
    }

    private fun qualified(expression: KtQualifiedExpression): Result {
        val selector = expression.selectorExpression ?: return Result(Kind.LEAF)
        val receiver = expression.receiverExpression.takeIf { sharesReceiver(selector) }
        val source = if (selector is KtCallExpression) selector else receiver ?: selector
        return Result(Kind.SELECTOR, listOfNotNull(selector, receiver), listOf(ValueOrigin.Expression(source)))
    }

    private fun callResult(call: KtCallExpression): Result {
        val results = returnedLambdaResults(call)
        val isShared = sharesReceiver(call)
        val receiver = if (isShared) withReceiverArgument(call) else null
        val children = results + listOfNotNull(receiver)
        return when {
            hasOpaqueResultCallback(call) -> {
                Result(Kind.OPAQUE, children, listOf(ValueOrigin.Unknown))
            }

            results.isNotEmpty() || hasResultCallback(call) -> {
                val sources = callbackSources(call, results)
                Result(if (sources.isEmpty()) Kind.NO_VALUE else Kind.CALLBACK, children, sources)
            }

            isShared -> {
                val origin = with(session) { callReceiverOrigin(call) } ?: ValueOrigin.Unknown
                Result(Kind.VIEW, children, listOf(origin))
            }

            session.resolvedFunction(call)?.fqNameString in COPIES -> {
                Result(Kind.COPY)
            }

            else -> {
                Result(Kind.OPAQUE)
            }
        }
    }

    private fun withReceiverArgument(call: KtCallExpression): KtExpression? =
        call.valueArguments.firstOrNull { session.isWithReceiverArgument(call, it) }?.getArgumentExpression()

    fun isNothingExpression(expression: KtExpression): Boolean = with(session) {
        val type = expression.expressionType ?: return false
        val isNull = type.isMarkedNullable && type.withNullability(false).isNothingType
        type.isNothingType || isNull
    }

    // The values a body produces: an expression body (a lambda's body is one) and each `return` that targets it.
    fun resultExpressions(declaration: KtDeclarationWithBody): List<KtExpression> =
        resultExpressionsCache.getOrPut(declaration) {
            val returned = returnsForRoot(declaration.enclosingRootDeclaration())[declaration].orEmpty()
            listOfNotNull(declaration.bodyExpression?.takeUnless { declaration.hasBlockBody() }) + returned
        }

    private fun returnsForRoot(root: KtDeclaration): Map<PsiElement, List<KtExpression>> =
        returnsByRoot.getOrPut(root) {
            root.collectDescendantsOfType<KtReturnExpression>()
                .mapNotNull { expression ->
                    val returned = expression.returnedExpression
                    returned?.let { returnTarget(expression)?.to(it) }
                }
                .groupBy(keySelector = { it.first }, valueTransform = { it.second })
        }

    // The declaration a `return` leaves: a function, accessor, or labeled lambda.
    fun returnTarget(expression: KtReturnExpression): PsiElement? = with(session) { expression.resolveSymbol()?.psi }

    fun standardLazyDelegate(property: KtProperty): KtExpression? = if (lazyDelegates.containsKey(property)) {
        lazyDelegates[property]
    } else {
        session.computeStandardLazyDelegate(property).also { lazyDelegates[property] = it }
    }

    fun valueExpression(property: KtProperty): KtExpression? =
        property.initializer ?: standardLazyDelegate(property) ?: property.getter?.bodyExpression

    // Assignments and overrides can replace the value read from a property.
    fun propertyForSourceTracing(variable: KaVariableSymbol): KtProperty? =
        (variable.psi as? KtProperty)?.takeUnless { it.isVar || variable.isOverridable() }

    // Every value a read of the property can produce, or null if an override, an unrecognized delegate, or an
    // assignment can supply one that this file doesn't show. What is assigned gets past a custom getter only where
    // the getter returns `field`, which has sources of its own.
    fun allReadSources(property: KtProperty): List<KtExpression>? {
        val isOverridable = with(session) { property.symbol }.isOverridable()
        val isIndirectDelegate = property.delegateExpression != null && standardLazyDelegate(property) == null
        if (isOverridable || isIndirectDelegate) return null
        val hasCustomGetter = property.getter?.hasBody() == true
        val assigned = if (hasCustomGetter) emptyList() else assignments.valuesOf(property)
        return assigned?.plus(propertyReadSources(property))
    }

    // Every value the backing field can hold. An override or a custom getter doesn't change it.
    fun allFieldSources(property: KtProperty): List<KtExpression>? {
        val initializer = property.fieldDeclaration?.initializer ?: property.initializer ?: return null
        return assignments.valuesOf(property)?.plus(initializer)
    }

    fun propertyReadSources(property: KtProperty): List<KtExpression> {
        val getter = property.getter?.takeIf { it.hasBody() }
        return if (getter != null) {
            resultExpressions(getter)
        } else {
            listOfNotNull(property.fieldDeclaration?.initializer ?: valueExpression(property))
        }
    }

    fun backingFieldTypeReference(property: KtProperty): KtTypeReference? {
        val explicitField = property.fieldDeclaration
        return if (explicitField != null) {
            explicitField.typeReference
        } else {
            property.typeReference ?: property.getter?.let { getter ->
                getter.typeReference?.takeIf { returnsField(getter) }
            }
        }
    }

    private fun returnsField(getter: KtPropertyAccessor): Boolean = getterReturnsField.getOrPut(getter) {
        // A non-local return can leave a callback on any invocation. Keep those paths separate from
        // paths that consume the result of the completed call, even if they share a local alias.
        resultExpressions(getter).groupBy { expression ->
            expression.parentsWithSelf.takeWhile { it != getter }.filterIsInstance<KtFunctionLiteral>().firstOrNull()
        }.any { (exit, results) -> hasFieldSource(getter, results, GetterInputs(exit)) }
    }

    // Any return path can establish that the getter's type covers its field. Follow sources (including
    // callback inputs and stable aliases), keeping result ownership and the alias's own finding separate.
    @Suppress("AvoidMutableCollections")
    private fun hasFieldSource(
        getter: KtPropertyAccessor,
        results: List<KtExpression>,
        inputs: GetterInputs,
    ): Boolean {
        val queue = ArrayDeque<ValueOrigin>()
        results.mapTo(queue, ValueOrigin::Expression)
        val seen = mutableSetOf<ValueOrigin>()
        while (queue.isNotEmpty()) {
            val origin = queue.removeFirst()
            if (!seen.add(origin)) continue
            val expression = (origin as? ValueOrigin.Expression)?.expression
            if (expression is KtNameReferenceExpression) {
                val symbol = with(session) { expression.resolveToCall()?.successfulVariableAccessCall()?.symbol }
                if (symbol is KaBackingFieldSymbol && symbol.owningProperty.psi == getter.property) return true
                queue.addAll(getterReferenceSources(expression, symbol, inputs))
            } else {
                queue.addAll(getterSources(origin, inputs))
            }
        }
        return false
    }

    private fun getterReferenceSources(
        reference: KtNameReferenceExpression,
        symbol: KaVariableSymbol?,
        inputs: GetterInputs,
    ): List<ValueOrigin> {
        if (symbol is KaValueParameterSymbol) return inputs.sources(parameterInput(symbol))
        val local = symbol?.let(::propertyForSourceTracing)?.takeIf { it.isLocal }
        return if (local != null) {
            listOf(ValueOrigin.Read(local))
        } else {
            listOfNotNull(sharedImplicitReceiver(reference)?.let(ValueOrigin::ImplicitReceiver))
        }
    }

    private fun getterSources(origin: ValueOrigin, inputs: GetterInputs): List<ValueOrigin> = when (origin) {
        is ValueOrigin.Expression -> {
            val expression = origin.expression
            if (expression is KtThisExpression) {
                inputs.sources(with(session) { thisReceiverOwner(expression) }?.let(::receiverInput))
            } else {
                val res = result(expression)
                if (res.kind == Kind.OPAQUE) skippedCallbackSources(expression) else res.sources
            }
        }

        is ValueOrigin.Read -> {
            propertyReadSources(origin.property).map(ValueOrigin::Expression)
        }

        is ValueOrigin.ImplicitReceiver -> {
            inputs.sources(receiverInput(origin.owner))
        }

        ValueOrigin.Unknown -> {
            emptyList()
        }
    }

    // A callback that isn't a lambda, such as a function reference, hides only its own result. The call
    // can still return what it does without that callback: its receiver, a seed, a sole element, or a
    // sibling lambda's result. Coverage needs every source, so only this any-path trace follows them.
    private fun skippedCallbackSources(expression: KtExpression): List<ValueOrigin> =
        (expression as? KtCallExpression)?.takeIf(::hasOpaqueResultCallback)
            ?.let { callbackSources(it, returnedLambdaResults(it)) }
            .orEmpty()

    // A completed reduction can return its last element directly. Earlier elements need a path
    // through the accumulator. Either parameter can be reached first, including through an alias.
    private inner class GetterInputs(private val exit: KtFunctionLiteral?) {
        @Suppress("AvoidMutableCollections")
        private val accumulators = mutableSetOf<KtFunction>()

        @Suppress("AvoidMutableCollections")
        private val pending = mutableMapOf<KtFunction, List<ValueOrigin>>()

        fun sources(input: CallbackInput?): List<ValueOrigin> {
            val (function, forwarded) = input ?: return emptyList()
            val origins = forwarded.origins
            return when {
                exit != null && function.isAncestor(exit, strict = false) -> {
                    // An early exit bypasses the call result. Its accumulator can still come from
                    // a previous invocation, and its current element can be any callback input.
                    if (forwarded.hasFeedback) {
                        origins + resultExpressions(function).map(ValueOrigin::Expression)
                    } else {
                        origins
                    }
                }

                forwarded.hasFeedback -> {
                    accumulators.add(function)
                    origins + pending.remove(function).orEmpty()
                }

                origins.size > 1 && function !in accumulators -> {
                    pending[function] = origins
                    origins.takeLast(1)
                }

                else -> {
                    origins
                }
            }
        }
    }

    // The value of this call, or of the property it delegates, is the result of the lambda passed as this argument.
    fun yieldsResultOf(call: KtCallExpression, argument: ValueArgument): Boolean =
        yieldsResultCache.getOrPut(argument) {
            val delegate = generateSequence<KtExpression>(call) { it.outerValueWrapper() }.lastOrNull()
            val property = (delegate?.parent as? KtPropertyDelegate)?.parent as? KtProperty
            val isLazyInitializer = property != null && standardLazyDelegate(property) == delegate &&
                session.isFunctionArgument(call, argument)
            isLazyInitializer || session.returnsResultOf(call, argument)
        }

    private fun implicitReceiver(expression: KtExpression): KaSymbol? = if (implicitReceivers.containsKey(expression)) {
        implicitReceivers[expression]
    } else {
        session.implicitReceiverOf(expression).also { implicitReceivers[expression] = it }
    }

    // The extension or lambda whose implicit receiver this call shares, e.g. `subList(0, 1)` inside
    // `fun MutableList<Int>.trim()` or `list.run { ... }`.
    fun sharedImplicitReceiver(expression: KtExpression): KaSymbol? {
        val receiver = implicitReceiver(expression)
        val isShared = receiver != null &&
            expression.getQualifiedExpressionForSelector() == null &&
            sharesReceiver(expression)
        return receiver.takeIf { isShared }
    }

    // Symbols of lambda parameters/receivers directly returned by this expression or its result children.
    fun returnedTargetSymbols(expression: KtExpression): Set<KaSymbol> {
        if (returnedTargets.containsKey(expression)) return returnedTargets[expression].orEmpty()
        @Suppress("AvoidMutableCollections")
        val stack = ArrayDeque<Pair<KtExpression, Boolean>>()
        stack.addLast(expression to false)
        while (stack.isNotEmpty()) {
            val (current, isExpanded) = stack.removeLast()
            if (returnedTargets.containsKey(current)) continue
            val children = result(current).children
            if (!isExpanded && children.any { !returnedTargets.containsKey(it) }) {
                stack.addLast(current to true)
                children.asReversed().forEach { child ->
                    if (!returnedTargets.containsKey(child)) stack.addLast(child to false)
                }
            } else {
                returnedTargets[current] = buildSet {
                    ownTargetSymbol(current)?.let(::add)
                    children.forEach { child -> addAll(returnedTargets[child].orEmpty()) }
                }
            }
        }
        return returnedTargets[expression].orEmpty()
    }

    private fun ownTargetSymbol(expression: KtExpression): KaSymbol? = when (expression) {
        is KtNameReferenceExpression -> {
            val variable = with(session) { expression.resolveToCall()?.successfulVariableAccessCall()?.symbol }
            variable as? KaValueParameterSymbol ?: sharedImplicitReceiver(expression)
        }

        is KtThisExpression -> {
            with(session) { thisReceiverOwner(expression) }
        }

        else -> {
            sharedImplicitReceiver(expression)
        }
    }

    // The results of the lambdas whose result this call returns or delegates, e.g. `mutableListOf(1)` in
    // `run { mutableListOf(1) }` or `by lazy { mutableListOf(1) }`.
    private fun returnedLambdaResults(call: KtCallExpression): List<KtExpression> = lambdaResultsCache.getOrPut(call) {
        call.valueArguments.asSequence()
            .filter { yieldsResultOf(call, it) }
            .mapNotNull { it.functionValue() }
            .flatMap(::resultExpressions)
            .toList()
    }

    // Kotlin can adapt a function value between an extension receiver and a first positional parameter.
    fun receiverOrigin(owner: KaSymbol): ValueOrigin? = receiverInput(owner)?.run { forwarded.origins.singleOrNull() }

    private fun receiverInput(owner: KaSymbol): CallbackInput? =
        (owner as? KaFunctionSymbol)?.takeIf { it.receiverParameter != null }
            ?.let { callbackInput(it, 0) }

    private fun parameterInput(parameter: KaValueParameterSymbol): CallbackInput? {
        val owner = with(session) { parameter.containingDeclaration } as? KaFunctionSymbol ?: return null
        val index = owner.valueParameters.indexOf(parameter)
        val receiverSlots = if (owner.receiverParameter != null) 1 else 0
        return if (index >= 0) callbackInput(owner, index + receiverSlots) else null
    }

    private data class CallbackInput(val function: KtFunction, val forwarded: ForwardedInput)

    private fun callbackInput(owner: KaFunctionSymbol, index: Int): CallbackInput? {
        val function = (owner.psi as? KtFunction)?.takeIf { it.isFunctionValue }
        val (call, argument) = function?.run { valueExpression.argumentCall() } ?: return null
        return CallbackInput(function, with(session) { forwardedInputOrigins(call, argument, index) })
    }

    fun parameterOrigins(parameter: KaValueParameterSymbol): List<ValueOrigin> {
        val (function, forwarded) = parameterInput(parameter) ?: return emptyList()
        val feedback = if (forwarded.hasFeedback) {
            AccumulatorTracer(function, parameter).trace()
        } else {
            emptyList()
        }
        return (forwarded.origins + feedback).distinct()
    }

    // Subsequent fold/reduce iterations feed previous lambda results back into the accumulator.
    // Paths that only forward the accumulator itself preserve its origins; other branches add new ones.
    @Suppress("AvoidMutableCollections")
    private inner class AccumulatorTracer(private val function: KtFunction, accumulator: KaValueParameterSymbol) {
        private val queue = ArrayDeque(resultExpressions(function))
        private val seen = IdentityHashMap<KtExpression, Boolean>()
        private val seenParams = mutableSetOf(accumulator)
        private val output = mutableListOf<ValueOrigin>()

        fun trace(): List<ValueOrigin> {
            while (queue.isNotEmpty()) {
                val expr = queue.removeFirst()
                if (seen.put(expr, true) != null || isNothingExpression(expr)) continue
                traceExpression(expr)
            }
            return output
        }

        private fun traceExpression(expr: KtExpression) {
            when (expr) {
                is KtNameReferenceExpression -> {
                    traceReference(expr)
                }

                is KtThisExpression -> {
                    val owner = with(session) { thisReceiverOwner(expr) }
                    if (owner != null && owner.isLocalTo(function)) {
                        enqueue(receiverOrigin(owner))
                    } else {
                        output.add(ValueOrigin.Expression(expr))
                    }
                }

                else -> {
                    traceComposite(expr)
                }
            }
        }

        private fun traceComposite(expr: KtExpression) {
            val res = result(expr)
            when (res.kind) {
                Kind.NO_VALUE -> {
                    // Paths that only throw or return null add no collection origins.
                }

                Kind.WRAPPER, Kind.CAST, Kind.BRANCHES, Kind.SELECTOR, Kind.VIEW, Kind.CALLBACK -> {
                    res.sources.forEach { origin ->
                        if (origin is ValueOrigin.ImplicitReceiver && origin.owner.isLocalTo(function)) {
                            enqueue(receiverOrigin(origin.owner))
                        } else {
                            enqueue(origin)
                        }
                    }
                }

                Kind.LEAF, Kind.COPY, Kind.OPAQUE -> {
                    output.add(ValueOrigin.Expression(expr))
                }
            }
        }

        private fun traceReference(expr: KtNameReferenceExpression) {
            val variable = with(session) { expr.resolveToCall()?.successfulVariableAccessCall()?.symbol }
            val localParam = (variable as? KaValueParameterSymbol)?.takeIf { it.isLocalTo(function) }
            if (localParam == null) {
                output.add(ValueOrigin.Expression(expr))
            } else if (seenParams.add(localParam)) {
                parameterOrigins(localParam).forEach(::enqueue)
            }
        }

        private fun enqueue(origin: ValueOrigin?) {
            when (origin) {
                is ValueOrigin.Expression -> queue.addLast(origin.expression)
                is ValueOrigin.ImplicitReceiver, is ValueOrigin.Read, ValueOrigin.Unknown -> output.add(origin)
                null -> Unit
            }
        }
    }

    private fun KaSymbol.isLocalTo(function: KtFunction): Boolean =
        psi?.let { function.isAncestor(it, strict = true) } == true

    internal data class ForwardedInput(val origins: List<ValueOrigin>, val hasFeedback: Boolean = false)

    // An empty fold or a reduction with fewer than two elements skips its callback. Keep the callback
    // as a result child, but only the seed or sole element can supply a collection value.
    private fun callbackSources(call: KtCallExpression, results: List<KtExpression>): List<ValueOrigin> =
        with(session) {
            val resolved = call.resolveToCall()?.successfulFunctionCallOrNull() ?: return listOf(ValueOrigin.Unknown)
            val sources = branches(results).sources
            when (resolved.symbol.fqNameString) {
                in RECEIVER_OR_LAMBDA_FQ_NAMES -> sources + (callReceiverOrigin(call) ?: ValueOrigin.Unknown)
                in FOLD_ACCUMULATOR_INDEX -> foldSources(call, resolved, sources)
                in REDUCTION_FQ_NAMES -> reductionSources(call, sources)
                in LOOKUP_FQ_NAMES -> sources + ValueOrigin.Unknown
                else -> sources
            }
        }

    internal enum class ReceiverEmptiness { EMPTY, NON_EMPTY, UNKNOWN }

    private fun KaSession.foldSources(
        call: KtCallExpression,
        resolved: KaFunctionCall<*>,
        sources: List<ValueOrigin>,
    ): List<ValueOrigin> = when (foldReceiverEmptiness(call)) {
        ReceiverEmptiness.NON_EMPTY -> sources
        ReceiverEmptiness.EMPTY -> listOf(firstParameterOrigin(resolved) ?: ValueOrigin.Unknown)
        ReceiverEmptiness.UNKNOWN -> sources + (firstParameterOrigin(resolved) ?: ValueOrigin.Unknown)
    }

    private fun KaSession.reductionSources(call: KtCallExpression, sources: List<ValueOrigin>): List<ValueOrigin> {
        val elements = fixedSizeReceiverElements(call) ?: return sources + ValueOrigin.Unknown
        val single = elements.singleOrNull()?.getArgumentExpression()
        return when {
            elements.isEmpty() -> emptyList()
            single != null -> listOf(ValueOrigin.Expression(single))
            else -> sources
        }
    }

    private fun hasResultCallback(call: KtCallExpression): Boolean =
        call.valueArguments.any { yieldsResultOf(call, it) }

    private fun hasOpaqueResultCallback(call: KtCallExpression): Boolean =
        call.valueArguments.any { yieldsResultOf(call, it) && it.functionValue() == null }

    // A lambda's or anonymous function's result, which a call such as `run` returns and `by lazy` delegates.
    private fun lambdaResultCall(expression: KtExpression, enclosing: PsiElement?): KtExpression? = when (enclosing) {
        is KtFunction -> functionBodyResultCall(expression, enclosing)
        is KtReturnExpression -> returnResultCall(expression, enclosing)
        else -> null
    }

    private fun functionBodyResultCall(expression: KtExpression, function: KtFunction): KtCallExpression? {
        val isExprBody = function.isFunctionValue && function.bodyExpression == expression && !function.hasBlockBody()
        return if (isExprBody) resultCall(function) else null
    }

    private fun returnResultCall(expression: KtExpression, returnExpression: KtReturnExpression): KtCallExpression? {
        val target = if (returnExpression.returnedExpression == expression) returnTarget(returnExpression) else null
        return (target as? KtFunction)?.takeIf { it.isFunctionValue }?.let(::resultCall)
    }

    // The call whose result is this function value's result, e.g. `run { ... }` or `by lazy { ... }`, but not
    // `forEach { ... }`.
    private fun resultCall(function: KtFunction): KtCallExpression? {
        val (call, argument) = function.valueExpression.argumentCall() ?: return null
        return call.takeIf { yieldsResultOf(it, argument) }
    }
}

private fun KaVariableSymbol.isOverridable(): Boolean = this is KaPropertySymbol && modality != KaSymbolModality.FINAL

private fun KaSession.computeIdentitySelector(expression: KtExpression, flow: CollectionValueFlow): Boolean {
    val callable = resolvedCallableOf(expression)
    val fqName = callable?.fqNameString
    val isDirect = fqName in IDENTITY_RECEIVER_FQ_NAMES
    val isScope = callable?.receiverParameter != null && fqName in SCOPE_FUNCTION_FQ_NAMES &&
        (expression as? KtCallExpression)?.let { lambdaMayReturnReceiver(it, flow) } == true
    return isDirect || isScope
}

private fun KaSession.computeReceiverSharing(expression: KtExpression, flow: CollectionValueFlow): Boolean {
    val callable = resolvedCallableOf(expression)
    val fqName = callable?.fqNameString
    val isExtensionScope = callable?.receiverParameter != null && fqName in SCOPE_FUNCTION_FQ_NAMES
    val isScopeFunction = isExtensionScope || fqName == WITH_FQ_NAME
    val isDirectShare = callable?.let { matchesOrOverrides(it, RECEIVER_SHARING_FQ_NAMES) } == true
    val isScopeShare = isScopeFunction &&
        (expression as? KtCallExpression)?.let { lambdaMayReturnReceiver(it, flow) } == true
    return isDirectShare || isScopeShare
}

// `let`, `run`, and `with` share their receiver when some result of their function argument can be that receiver.
private fun KaSession.lambdaMayReturnReceiver(call: KtCallExpression, flow: CollectionValueFlow): Boolean {
    val function = call.valueArguments.firstNotNullOfOrNull { argument ->
        argument.functionValue()?.takeIf { isFunctionArgument(call, argument) }
    }
    val symbol = function?.symbol as? KaFunctionSymbol ?: return false
    val expected = buildSet<KaSymbol> {
        symbol.valueParameters.singleOrNull()?.let(::add)
        if (symbol.receiverParameter != null) add(symbol)
    }
    return expected.isNotEmpty() && flow.resultExpressions(function).any { expression ->
        flow.returnedTargetSymbols(expression).any(expected::contains)
    }
}

// The function a call or the property an access resolves to.
internal fun KaSession.resolvedCallableOf(expression: KtExpression): KaCallableSymbol? {
    val call = expression.resolveToCall()
    return call?.successfulFunctionCallOrNull()?.symbol ?: call?.successfulVariableAccessCall()?.symbol
}

// The declaration that owns the implicit receiver a call uses: an extension function, a lambda, or a class.
internal fun KaSession.implicitReceiverOf(expression: KtExpression): KaSymbol? {
    val info = expression.resolveToCall()
    val call = info?.successfulFunctionCallOrNull() ?: info?.successfulVariableAccessCall()
    val receiver = (call?.extensionReceiver ?: call?.dispatchReceiver)?.unwrapSmartCast() as? KaImplicitReceiverValue
    return receiver?.run { unwrapReceiverOwner(symbol) }
}

// The declarations that own the implicit receivers an element passes for context parameters. A compound assignment,
// a loop and a delegate each make several calls, and any of those can take one.
internal fun KaSession.implicitContextOwnersOf(element: KtResolvableCall): List<KaSymbol> =
    implicitOwners(element.resolveCall()?.calls.orEmpty().flatMap { it.contextArguments })

// The declarations that own every implicit receiver an element uses, in each call it makes: the object that a member
// is called on, the receiver of an extension, and the value for a context parameter. A member extension called on a
// written value still takes the object that declares it.
internal fun KaSession.implicitOwnersOf(element: KtResolvableCall): List<KaSymbol> {
    val receivers = element.resolveCall()?.calls.orEmpty().flatMap {
        listOfNotNull(it.dispatchReceiver, it.extensionReceiver) + it.contextArguments
    }
    return implicitOwners(receivers)
}

private fun implicitOwners(receivers: List<KaReceiverValue>): List<KaSymbol> = receivers.mapNotNull { receiver ->
    (receiver.unwrapSmartCast() as? KaImplicitReceiverValue)?.run { unwrapReceiverOwner(symbol) }
}

// The declaration that owns the receiver `this` refers to: an extension function, a lambda, or a class.
internal fun KaSession.thisReceiverOwner(expression: KtThisExpression): KaSymbol? =
    expression.resolveSymbol()?.let(::unwrapReceiverOwner)

private fun unwrapReceiverOwner(symbol: KaSymbol): KaSymbol =
    if (symbol is KaReceiverParameterSymbol) symbol.owningCallableSymbol else symbol

private fun KaReceiverValue.unwrapSmartCast(): KaReceiverValue = (this as? KaSmartCastedReceiverValue)?.original ?: this

// A known forwarding call can return the result of a lambda whose result type matches the call's type parameter.
private fun KaSession.returnsResultOf(call: KtCallExpression, argument: ValueArgument): Boolean {
    val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
        ?.takeIf { it.symbol.fqNameString in RESULT_FORWARDING_FQ_NAMES }
        ?: return false
    val mapped = argument.getArgumentExpression()?.let(resolved.valueArgumentMapping::get)
    val parameterType = mapped?.run { symbol.returnType }
    val lambdaResult = (parameterType as? KaFunctionType)?.returnType as? KaTypeParameterType
    val typeParameter = resolved.symbol.returnType as? KaTypeParameterType
    return typeParameter != null && lambdaResult?.symbol == typeParameter.symbol
}

internal fun KaSession.isFunctionArgument(call: KtCallExpression, argument: ValueArgument): Boolean {
    val mapping = call.resolveToCall()?.successfulFunctionCallOrNull()?.valueArgumentMapping
    val parameter = argument.getArgumentExpression()?.let { mapping?.get(it)?.symbol }
    return parameter?.returnType is KaFunctionType
}

private fun KaSession.isWithReceiverArgument(call: KtCallExpression, argument: ValueArgument): Boolean {
    val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
        ?.takeIf { it.symbol.fqNameString == WITH_FQ_NAME }
        ?: return false
    val firstParameter = resolved.symbol.valueParameters.firstOrNull()
    val mapped = argument.getArgumentExpression()?.let(resolved.valueArgumentMapping::get)?.symbol
    return firstParameter != null && mapped == firstParameter
}

private fun KaSession.forwardedInputOrigins(
    call: KtCallExpression,
    argument: ValueArgument,
    inputIndex: Int,
): CollectionValueFlow.ForwardedInput {
    val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
        ?.takeIf { isFunctionArgument(call, argument) }
        ?: return CollectionValueFlow.ForwardedInput(emptyList())
    val name = resolved.symbol.fqNameString
    val isReceiverInput = inputIndex == 0 && name in RECEIVER_FORWARDING_SCOPE_FQ_NAMES &&
        resolved.symbol.receiverParameter != null
    val isFoldAccumulator = FOLD_ACCUMULATOR_INDEX[name] == inputIndex &&
        resolved.symbol.returnType is KaTypeParameterType
    return when {
        inputIndex == 0 && name == WITH_FQ_NAME -> {
            CollectionValueFlow.ForwardedInput(listOfNotNull(firstParameterOrigin(resolved)))
        }

        isReceiverInput -> {
            CollectionValueFlow.ForwardedInput(listOfNotNull(callReceiverOrigin(call)))
        }

        isFoldAccumulator -> {
            val isMultiStep = fixedSizeReceiverElements(call)?.size != 1
            CollectionValueFlow.ForwardedInput(listOfNotNull(firstParameterOrigin(resolved)), hasFeedback = isMultiStep)
        }

        else -> {
            reductionInputOrigins(call, name, inputIndex)
        }
    }
}

private fun KaSession.reductionInputOrigins(
    call: KtCallExpression,
    name: String?,
    inputIndex: Int,
): CollectionValueFlow.ForwardedInput {
    val (accumulator, element) = REDUCTION_PARAMETER_ROLES[name]
        ?: return CollectionValueFlow.ForwardedInput(emptyList())
    val elements = fixedSizeReceiverElements(call).orEmpty()
    // Left reductions start with the first value, right reductions with the last. Only subsequent
    // invocations can receive a previous callback result as their accumulator.
    val ordered = if (accumulator < element) elements else elements.asReversed()
    val inputs = when (inputIndex) {
        accumulator -> ordered.take(1)
        element -> ordered.drop(1)
        else -> emptyList()
    }
    val origins = inputs.mapNotNull {
        it.getArgumentExpression()?.let(CollectionValueFlow.ValueOrigin::Expression)
    }
    val isMultiStep = inputIndex == accumulator && elements.size > 2
    return CollectionValueFlow.ForwardedInput(origins, hasFeedback = isMultiStep)
}

private fun KaSession.firstParameterOrigin(resolved: KaFunctionCall<*>): CollectionValueFlow.ValueOrigin? =
    firstParameterArgument(resolved)?.let(CollectionValueFlow.ValueOrigin::Expression)

private fun KaSession.firstParameterArgument(resolved: KaFunctionCall<*>): KtExpression? {
    val firstParameter = resolved.symbol.valueParameters.firstOrNull() ?: return null
    return resolved.valueArgumentMapping.entries.firstOrNull { (_, param) -> param.symbol == firstParameter }?.key
}

// Whether a fold receiver is statically known empty or non-empty. Kept separate from exact size
// inference because multi-element set factories and mixed spread arguments still guarantee at least
// one element, and string literals have no collection factory call.
private fun KaSession.foldReceiverEmptiness(call: KtCallExpression): CollectionValueFlow.ReceiverEmptiness {
    val receiver = call.getQualifiedExpressionForSelector()?.run { KtPsiUtil.deparenthesize(receiverExpression) }
    return if (receiver is KtStringTemplateExpression) {
        stringTemplateEmptiness(receiver)
    } else {
        resolvedReceiverFactory(call)?.let { (factory, resolved) -> factoryEmptiness(factory, resolved) }
            ?: CollectionValueFlow.ReceiverEmptiness.UNKNOWN
    }
}

private fun factoryEmptiness(
    factory: KtCallExpression,
    resolved: KaFunctionCall<*>,
): CollectionValueFlow.ReceiverEmptiness {
    val fqName = resolved.symbol.fqNameString
    val isKnown = fqName in FIXED_SIZE_COLLECTION_FACTORIES || fqName in SET_COLLECTION_FACTORIES
    val args = factory.valueArguments
    return when {
        !isKnown -> CollectionValueFlow.ReceiverEmptiness.UNKNOWN
        args.isEmpty() -> CollectionValueFlow.ReceiverEmptiness.EMPTY
        resolved.plainElementArguments(factory).isNotEmpty() -> CollectionValueFlow.ReceiverEmptiness.NON_EMPTY
        else -> CollectionValueFlow.ReceiverEmptiness.UNKNOWN
    }
}

private fun stringTemplateEmptiness(template: KtStringTemplateExpression): CollectionValueFlow.ReceiverEmptiness =
    when {
        template.entries.isEmpty() -> CollectionValueFlow.ReceiverEmptiness.EMPTY
        template.entries.any(::hasNonEmptyText) -> CollectionValueFlow.ReceiverEmptiness.NON_EMPTY
        else -> CollectionValueFlow.ReceiverEmptiness.UNKNOWN
    }

private fun hasNonEmptyText(entry: PsiElement): Boolean = when (entry) {
    is KtEscapeStringTemplateEntry -> true
    is KtLiteralStringTemplateEntry -> entry.text.isNotEmpty()
    else -> false
}

// Exact elements in iteration order when the receiver's size and element positions are statically fixed.
// Multi-element set factories are excluded because duplicate elements can reduce the runtime size.
private fun KaSession.fixedSizeReceiverElements(call: KtCallExpression): List<KtValueArgument>? =
    resolvedReceiverFactory(call)?.let { (factory, resolved) ->
        val fqName = resolved.symbol.fqNameString
        val isSet = fqName in SET_COLLECTION_FACTORIES
        val isKnown = isSet || fqName in FIXED_SIZE_COLLECTION_FACTORIES
        val args = factory.valueArguments
        val isFixedCount = isKnown && (!isSet || args.size <= 1) &&
            resolved.plainElementArguments(factory).size == args.size
        args.takeIf { isFixedCount }
    }

private fun KaSession.resolvedReceiverFactory(call: KtCallExpression): Pair<KtCallExpression, KaFunctionCall<*>>? {
    val factory = call.getQualifiedExpressionForSelector()?.run { receiverExpression.valueCall() }
    val resolved = factory?.resolveToCall()?.successfulFunctionCallOrNull()
        ?.takeIf { it.symbol.valueParameters.size <= 1 }
    return if (factory != null && resolved != null) factory to resolved else null
}

// The arguments that each supply exactly one element. A spread (`*xs`) or named vararg argument (`elements = xs`)
// supplies an array of unknown size instead. Every read of `valueArgumentMapping` builds a new map of all the
// arguments, so read it once for the whole call rather than once per argument.
private fun KaFunctionCall<*>.plainElementArguments(factory: KtCallExpression): List<KtValueArgument> {
    val mapping = valueArgumentMapping
    return factory.valueArguments.filter { argument ->
        val mapped = argument.takeIf { it.getSpreadElement() == null }
            ?.getArgumentExpression()
            ?.let(mapping::get)
            ?.symbol
        mapped != null && !(argument.isNamed() && mapped.isVararg)
    }
}

private fun KaSession.callReceiverOrigin(call: KtCallExpression): CollectionValueFlow.ValueOrigin? {
    val explicit = call.getQualifiedExpressionForSelector()?.run {
        CollectionValueFlow.ValueOrigin.Expression(receiverExpression)
    }
    return explicit ?: implicitReceiverOf(call)?.let(CollectionValueFlow.ValueOrigin::ImplicitReceiver)
}

// The full delegate expression is the reporting site, even if the factory call is qualified or wrapped. Only the
// standard `Lazy.getValue` without a `provideDelegate` makes the lambda's result the property's value.
private fun KaSession.computeStandardLazyDelegate(property: KtProperty): KtExpression? {
    val delegate = property.delegateExpression ?: return null
    val factory = delegate.valueCall()?.let { resolvedFunction(it) }
    val call = property.delegate?.resolveCall()
    val getter = call?.takeIf { it.provideDelegateCall == null }?.run { valueGetterCall.symbol }
    val receiverType = getter?.receiverParameter?.returnType
    val isStandardGetter = getter?.fqNameString == "kotlin.getValue" && receiverType?.fqNameString == "kotlin.Lazy"
    return delegate.takeIf { factory?.fqNameString == "kotlin.lazy" && isStandardGetter }
}

// The enclosing expression for the same call, through wrappers and package qualifiers.
internal fun KtExpression.outerValueWrapper(): KtExpression? = when (val enclosing = parent) {
    is KtQualifiedExpression -> enclosing.takeIf { it.selectorExpression == this }
    is KtParenthesizedExpression -> enclosing
    is KtLabeledExpression -> enclosing
    is KtAnnotatedExpression -> enclosing
    else -> null
}

internal fun KtExpression.valueCall(): KtCallExpression? = when (val expression = KtPsiUtil.deparenthesize(this)) {
    is KtCallExpression -> expression
    is KtQualifiedExpression -> expression.selectorExpression as? KtCallExpression
    else -> null
}

internal fun KtExpression.argumentCall(): Pair<KtCallExpression, KtValueArgument>? {
    val outer = generateSequence(this) { it.outerValueWrapper() }.lastOrNull()
    val argument = outer?.parent as? KtValueArgument ?: return null
    val call = ((argument.parent as? KtValueArgumentList)?.parent ?: argument.parent) as? KtCallExpression
    return call?.let { it to argument }
}

// The lambda or anonymous function passed as this argument, through labels, annotations, and parentheses.
internal fun ValueArgument.functionValue(): KtFunction? =
    when (val expression = KtPsiUtil.deparenthesize(getArgumentExpression())) {
        is KtLambdaExpression -> expression.functionLiteral
        is KtNamedFunction -> expression.takeIf { it.name == null }
        else -> null
    }

internal val KtFunction.valueExpression: KtExpression
    get() = (this as? KtFunctionLiteral)?.parent as? KtLambdaExpression ?: this

// A lambda or anonymous function, which is a value rather than a declaration of its own.
internal val KtDeclaration.isFunctionValue: Boolean
    get() {
        val isAnonymous = this is KtNamedFunction && name == null
        return this is KtFunctionLiteral || isAnonymous
    }

private fun KtDeclarationWithBody.enclosingRootDeclaration(): KtDeclaration =
    parentsWithSelf.filterIsInstance<KtDeclaration>().lastOrNull { it !is KtClassOrObject } ?: this

private const val CHILD_SET_THRESHOLD = 4

private val COPIES = setOf(
    "kotlin.collections.toMutableList",
    "kotlin.collections.toMutableMap",
    "kotlin.collections.toMutableSet",
)

private const val WITH_FQ_NAME = "kotlin.with"
private const val COLLECTION_IF_EMPTY_FQ_NAME = "kotlin.collections.ifEmpty"

private val SCOPE_FUNCTION_FQ_NAMES = setOf("kotlin.let", "kotlin.run")

private val RECEIVER_FORWARDING_SCOPE_FQ_NAMES = SCOPE_FUNCTION_FQ_NAMES +
    setOf("kotlin.apply", "kotlin.also", "kotlin.takeIf", "kotlin.takeUnless")

private val RECEIVER_OR_LAMBDA_FQ_NAMES = setOf(
    COLLECTION_IF_EMPTY_FQ_NAME,
    "kotlin.text.ifEmpty",
    "kotlin.text.ifBlank",
)

private val FOLD_ACCUMULATOR_INDEX = mapOf(
    "kotlin.collections.fold" to 0,
    "kotlin.collections.foldIndexed" to 1,
    "kotlin.collections.foldRight" to 1,
    "kotlin.collections.foldRightIndexed" to 2,
    "kotlin.sequences.fold" to 0,
    "kotlin.sequences.foldIndexed" to 1,
    "kotlin.text.fold" to 0,
    "kotlin.text.foldIndexed" to 1,
    "kotlin.text.foldRight" to 1,
    "kotlin.text.foldRightIndexed" to 2,
)

// Pair of (accumulatorIndex, elementIndex) for each reduction helper.
private val REDUCTION_PARAMETER_ROLES = mapOf(
    "kotlin.collections.reduce" to (0 to 1),
    "kotlin.collections.reduceIndexed" to (1 to 2),
    "kotlin.collections.reduceOrNull" to (0 to 1),
    "kotlin.collections.reduceIndexedOrNull" to (1 to 2),
    "kotlin.collections.reduceRight" to (1 to 0),
    "kotlin.collections.reduceRightOrNull" to (1 to 0),
    "kotlin.collections.reduceRightIndexed" to (2 to 1),
    "kotlin.collections.reduceRightIndexedOrNull" to (2 to 1),
    "kotlin.sequences.reduce" to (0 to 1),
    "kotlin.sequences.reduceIndexed" to (1 to 2),
    "kotlin.sequences.reduceOrNull" to (0 to 1),
    "kotlin.sequences.reduceIndexedOrNull" to (1 to 2),
)

private val REDUCTION_FQ_NAMES = REDUCTION_PARAMETER_ROLES.keys

private val LOOKUP_FQ_NAMES = setOf(
    "kotlin.collections.getOrPut",
    "kotlin.collections.getOrElse",
    "kotlin.collections.elementAtOrElse",
    "kotlin.sequences.elementAtOrElse",
    "kotlin.concurrent.getOrSet",
    "kotlin.getOrElse",
)

private val FIXED_SIZE_COLLECTION_FACTORIES = setOf(
    "kotlin.arrayOf",
    "kotlin.booleanArrayOf",
    "kotlin.byteArrayOf",
    "kotlin.charArrayOf",
    "kotlin.doubleArrayOf",
    "kotlin.emptyArray",
    "kotlin.floatArrayOf",
    "kotlin.intArrayOf",
    "kotlin.longArrayOf",
    "kotlin.shortArrayOf",
    "kotlin.ubyteArrayOf",
    "kotlin.uintArrayOf",
    "kotlin.ulongArrayOf",
    "kotlin.ushortArrayOf",
    "kotlin.collections.arrayListOf",
    "kotlin.collections.emptyList",
    "kotlin.collections.emptySet",
    "kotlin.collections.listOf",
    "kotlin.collections.mutableListOf",
    "kotlin.sequences.emptySequence",
    "kotlin.sequences.sequenceOf",
)

private val SET_COLLECTION_FACTORIES = setOf(
    "kotlin.collections.hashSetOf",
    "kotlin.collections.linkedSetOf",
    "kotlin.collections.mutableSetOf",
    "kotlin.collections.setOf",
    "kotlin.collections.sortedSetOf",
)

private val RESULT_FORWARDING_FQ_NAMES = SCOPE_FUNCTION_FQ_NAMES + RECEIVER_OR_LAMBDA_FQ_NAMES +
    REDUCTION_FQ_NAMES + LOOKUP_FQ_NAMES + FOLD_ACCUMULATOR_INDEX.keys + setOf(
        // Standard library.
        WITH_FQ_NAME,
        "kotlin.synchronized",
        "kotlin.use",
        "kotlin.io.use",
        "kotlin.io.useLines",
        "kotlin.io.path.useLines",
        "kotlin.concurrent.withLock",
        "kotlin.concurrent.read",
        "kotlin.concurrent.write",
        "kotlin.fold",
        // kotlinx.coroutines.
        "kotlinx.coroutines.withContext",
        "kotlinx.coroutines.coroutineScope",
        "kotlinx.coroutines.supervisorScope",
        "kotlinx.coroutines.withTimeout",
        "kotlinx.coroutines.withTimeoutOrNull",
        "kotlinx.coroutines.runBlocking",
        "kotlinx.coroutines.runInterruptible",
        "kotlinx.coroutines.sync.withLock",
        "kotlinx.coroutines.sync.withPermit",
    )

private val IDENTITY_RECEIVER_FQ_NAMES = setOf(
    "kotlin.apply",
    "kotlin.also",
    "kotlin.takeIf",
    "kotlin.takeUnless",
    "kotlin.collections.onEach",
    "kotlin.collections.onEachIndexed",
)

private val RECEIVER_SHARING_FQ_NAMES = IDENTITY_RECEIVER_FQ_NAMES + setOf(
    // Calls that return their receiver or a fallback.
    "kotlin.collections.ifEmpty",
    // Views backed by their receiver.
    "kotlin.collections.MutableMap.keys",
    "kotlin.collections.MutableMap.values",
    "kotlin.collections.MutableMap.entries",
    "kotlin.collections.MutableIterable.iterator",
    "kotlin.collections.MutableList.listIterator",
    "kotlin.collections.MutableList.subList",
    "kotlin.collections.asReversed",
    "kotlin.collections.withDefault",
)
