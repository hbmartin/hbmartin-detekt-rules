@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Finding
import me.haroldmartin.detektrules.CollectionCoverage.Kind
import me.haroldmartin.detektrules.CollectionCoverage.Node
import me.haroldmartin.detektrules.CollectionValueFlow.ValueOrigin
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaBackingFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypePointer
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBackingField
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtContextParameterList
import org.jetbrains.kotlin.psi.KtContextReceiver
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDelegatedSuperTypeEntry
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtIntersectionType
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.types.Variance
import java.util.IdentityHashMap

// All semantic facts live inside one file visit. Eligibility comes from the signature or the
// surrounding expression. Only the final graph pass decides which eligible calls are duplicates.
internal class MutableCollectionAnalysis(
    private val session: KaSession,
    private val isPrivateAndLocalAllowed: Boolean,
    allowedTypes: AllowedCollectionTypes,
    private val suppressions: MutableCollectionSuppressions,
) {
    private val flow = CollectionValueFlow(session)
    private val types = CollectionTypes(session, allowedTypes)
    private val sites = CollectionSignatureSites(
        flow = flow,
        types = types,
        writtenType = ::writtenType,
        exposedType = ::exposedFunctionType,
    )

    @Suppress("AvoidMutableCollections")
    private val annotationTypes = IdentityHashMap<KtTypeReference, KaType?>()

    val candidates = CollectionCandidates(suppressions)

    @Suppress("AvoidMutableCollections")
    private val declarations = mutableListOf<KtCallableDeclaration>()

    @Suppress("AvoidMutableCollections")
    private val builderArguments = IdentityHashMap<KtFunction, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val coveredCalls = IdentityHashMap<KtCallExpression, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val resultOwners = IdentityHashMap<KtExpression, KtExpression?>()

    @Suppress("AvoidMutableCollections")
    private val exposedFunctionTypes = IdentityHashMap<KtExpression, KaFunctionType?>()

    @Suppress("AvoidMutableCollections")
    private val readOnlyIteratorProperties = IdentityHashMap<KtProperty, Boolean>()

    @Suppress("AvoidMutableCollections")
    private val readOnlyIteratorFields = IdentityHashMap<KtProperty, Boolean>()

    fun collectSignature(declaration: KtCallableDeclaration) {
        declarations.add(declaration)
    }

    fun collectCall(expression: KtCallExpression) {
        reportableCollectionType(expression)?.let { candidates.record(expression, render(it), expression) }
    }

    data class Work(
        val classifications: Int,
        val relationships: Int,
        val nodes: Int,
        val edges: Int,
        val builderLookups: Int,
    )

    data class Result(val findings: List<Finding>, val work: Work)

    // Declarations were collected after their children. Credit visible callback returns
    // before checking enclosing declarations, with the final set of call sites fixed.
    private fun selectedFindings(selected: Set<KtCallExpression>): List<Finding> {
        candidates.recordSelected(selected, sites)
        for (declaration in declarations) {
            if (declaration is KtFunction && declaration.isFunctionValue) {
                val value = declaration.valueExpression
                reportableExposedReturn(declaration)?.let { type ->
                    candidates.record(value, type)
                    if (!suppressions.appliesTo(value)) sites.record(value)
                }
            } else {
                candidates.signature(declaration, reportableResultArguments(declaration))
            }
        }
        return candidates.selected(selected)
    }

    // Only reachable origins enter the graph. In particular, a hidden factory never seeds
    // coverage, even if this particular detekt instance eventually emits the site.
    fun result(): Result {
        val calls = candidates.calls()
        val graph = sourceGraph(calls)
        val solution = CollectionCoverage(graph).solve()
        val selected = calls.keys.filter { call ->
            val key = ValueOrigin.Expression(call)
            key in solution.selected || key !in solution.covered
        }.toSet()
        val findings = selectedFindings(selected)
        val work = Work(
            classifications = types.classifications,
            relationships = flow.relationshipCount,
            nodes = solution.visits,
            edges = solution.edgeVisits,
            builderLookups = builderArguments.size,
        )
        return Result(findings, work)
    }

    @Suppress("AvoidMutableCollections")
    private fun sourceGraph(
        calls: Map<KtCallExpression, CollectionCandidates.Visibility>,
    ): Map<ValueOrigin, Node<ValueOrigin>> = buildMap {
        val queue = ArrayDeque<ValueOrigin>()
        calls.keys.mapTo(queue, ValueOrigin::Expression)
        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            if (key !in this) {
                val node = describe(key, calls)
                put(key, node)
                queue.addAll(node.sources)
            }
        }
    }

    private fun describe(
        origin: ValueOrigin,
        calls: Map<KtCallExpression, CollectionCandidates.Visibility>,
    ): Node<ValueOrigin> = when (origin) {
        is ValueOrigin.Expression -> expressionNode(origin.expression, calls)
        is ValueOrigin.ImplicitReceiver -> receiverNode(origin.owner)
        is ValueOrigin.Read -> propertyNode(origin.property)
        ValueOrigin.Unknown -> Node(Kind.UNKNOWN)
    }

    // A stable read can see the narrower field even when the property exposes a read-only type.
    // Suppressing only the factory leaves the read dependent on its actual sources.
    private fun isExplicitFieldCovered(property: KtProperty): Boolean {
        val field = property.fieldDeclaration ?: return false
        val type = field.typeReference
        return !suppressions.enclosesBinding(property) &&
            (suppressions.appliesTo(type ?: field) || type?.let(::typeOf) != null)
    }

    private fun propertyNode(property: KtProperty): Node<ValueOrigin> {
        if (isExplicitFieldCovered(property)) return Node(Kind.COVERED)
        val rawSources = flow.propertyReadSources(property)
        val sources = rawSources.filterNot(flow::isNothingExpression)
        val kind = if (property.isLocal) Kind.ALL else Kind.READ
        return if (rawSources.isNotEmpty() && sources.isEmpty()) {
            Node(Kind.COVERED)
        } else {
            Node(kind, sources.map(ValueOrigin::Expression))
        }
    }

    fun reportableInferredType(value: KtExpression): String? = inferredMutableType(value)?.let(::render)

    private fun checksSignature(declaration: KtCallableDeclaration): Boolean =
        !isPrivateAndLocalAllowed || isExposed(declaration)

    private fun resultValue(declaration: KtCallableDeclaration): KtExpression? = when (declaration) {
        is KtProperty -> valueExpression(declaration)
        is KtNamedFunction -> declaration.bodyExpression
        else -> null
    }

    private fun reportableResultArguments(declaration: KtCallableDeclaration): List<String> {
        val value = resultValue(declaration)
        val isDelegated = declaration is KtProperty && isIndirectDelegate(declaration)
        val isComponent = declaration is KtDestructuringDeclarationEntry && declaration.isImplicitEntry
        val isInferred = isComponent || isDelegated || value?.let(::inferredDeclaration) == declaration
        if (!isInferred || !checksSignature(declaration)) return emptyList()
        val result = returnTypeOf(declaration)
        val positions = buildList {
            if (isDelegated && types.isMutableCollection(result)) add("property type (${render(result)})")
            val remaining = if (declaration is KtDestructuringDeclarationEntry) {
                sites.remainingForEntry(declaration, result)
            } else {
                sites.remaining(value, result)
            }
            remaining.forEach { add("${it.path} (${render(it.type)})") }
        }
        return positions.takeIf { it.isEmpty() || !isInsideCollectionBuilder(declaration) }
            .orEmpty()
            .take(MAX_MUTABLE_POSITIONS)
    }

    private fun isIndirectDelegate(property: KtProperty): Boolean =
        property.declaredTypeReference == null && property.delegateExpression != null &&
            valueExpression(property) == null

    private fun reportableExposedReturn(function: KtFunction): String? {
        val isUntypedValue = function.isFunctionValue && function.typeReference == null
        val returnType = function.takeIf { isUntypedValue }?.let { exposedFunctionType(it.valueExpression)?.returnType }
        return returnType?.takeIf(types::isMutableCollection)
            ?.takeUnless { sites.hasReturnSite(function) }
            ?.takeUnless { isInsideCollectionBuilder(function) }
            ?.let(::render)
    }

    fun reportableType(reference: KtTypeReference): String? {
        val isLocalAllowed = isPrivateAndLocalAllowed && !reference.isInFunctionValueHeader &&
            isInPrivateOrLocalScope(reference)
        val type = if (reference.parent is KtIntersectionType || isLocalAllowed) null else writtenType(reference)
        val classifier = type as? KaClassType
        val argCount = reference.writtenUserArgCount()
        val hasImplicit = classifier != null &&
            types.implicitMutablePaths(classifier, argCount, limit = 1).isNotEmpty()
        val isMutable = type != null && (types.isMutableCollection(type) || hasImplicit)
        return type?.takeIf { isMutable }
            ?.takeUnless { isPrivateAndLocalAllowed && isTypeUseAllowed(reference) }
            ?.takeUnless { isInsideCollectionBuilder(reference) }
            ?.let(::render)
    }

    fun reportableComponentType(entry: KtDestructuringDeclarationEntry): String? =
        reportableComponent(entry)?.let(::render)

    fun valueExpression(property: KtProperty): KtExpression? = flow.valueExpression(property)

    private fun render(type: KaType): String = with(session) {
        type.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
    }

    private fun typeOf(reference: KtTypeReference): KaType? = writtenType(reference)
        ?.takeIf(types::isMutableCollection)
        ?.takeUnless { isPrivateAndLocalAllowed && isTypeUseAllowed(reference) }

    // FIR resolves the outer vararg annotation to an array. Only a real parameter has an element type symbol.
    private fun writtenType(reference: KtTypeReference): KaType? = with(session) {
        (reference.varargParameter?.symbol as? KaValueParameterSymbol)?.returnType ?: resolvedType(reference)
    }

    // FIR keeps no element for a type nested in an anonymous function's context parameter. Read the written
    // argument from its enclosing type. An annotation has its own type, outside the enclosing type's arguments.
    private fun resolvedType(reference: KtTypeReference): KaType? = with(session) {
        val enclosing = reference
            .takeIf { it.isNestedInFunctionValueContext }
            ?.getStrictParentOfType<KtTypeReference>()
            ?: return reference.type
        val annotation = reference.getStrictParentOfType<KtAnnotationEntry>()
        if (annotation?.typeReference == reference) {
            annotationType(reference)
        } else {
            val type = resolvedType(enclosing)?.lowerBoundIfFlexible()
            val written = type?.abbreviation ?: type as? KaClassType
            written?.argumentType(enclosing.argumentIndex(reference))
        }
    }

    // Resolve the annotation in the original lexical context, where imports and enclosing type parameters apply.
    // Its type arguments are metadata and have no exposed position in allowPrivateAndLocal mode.
    private fun annotationType(reference: KtTypeReference): KaType? = when {
        isPrivateAndLocalAllowed -> {
            null
        }

        annotationTypes.containsKey(reference) -> {
            annotationTypes[reference]
        }

        else -> {
            val fragment = KtPsiFactory(reference.project).createTypeCodeFragment(reference.text, reference)
            val resolved = fragment.getContentElement()?.let { content ->
                val pointer = analyzeWithSession(fragment) { content.type.createPointer() }
                restorePointer(pointer)
            }
            annotationTypes[reference] = resolved
            resolved
        }
    }

    private fun restorePointer(pointer: KaTypePointer<KaType>): KaType? = with(session) { pointer.restore() }

    private fun componentType(entry: KtDestructuringDeclarationEntry): KaType? =
        with(session) { entry.returnType }.takeIf { types.isMutableCollection(it) }

    private fun reportableComponent(entry: KtDestructuringDeclarationEntry): KaType? {
        val isAllowedScope = isPrivateAndLocalAllowed && isInPrivateOrLocalScope(entry)
        if (!entry.isImplicitEntry || isAllowedScope) return null
        return componentType(entry)?.takeUnless { isInsideCollectionBuilder(entry) }
    }

    private fun inferredMutableType(value: KtExpression): KaType? {
        val declaration = inferredDeclaration(value) ?: return null
        val isAllowedScope = isPrivateAndLocalAllowed && !isExposed(declaration) && isInPrivateOrLocalScope(value)
        return declaration.takeUnless { isAllowedScope }
            ?.let(::returnTypeOf)
            ?.takeIf(types::isMutableCollection)
            ?.takeUnless { isInsideCollectionBuilder(value) || isReadOnlySourceIterator(value, it) }
    }

    // An iterator can only change what it iterates over. Java's `Iterable.iterator()` always returns a
    // `MutableIterator`, so one whose reachable origins are all non-mutable Java `Iterable.iterator()` calls isn't
    // mutable either. A Kotlin override that returns a `MutableIterator` chose to.
    private fun isReadOnlySourceIterator(value: KtExpression, type: KaType): Boolean =
        type.fqNameString == MUTABLE_ITERATOR_FQ_NAME && hasOnlyReadOnlyIteratorOrigins(listOf(value), flow, types)

    private fun isReadOnlyIteratorCall(expression: KtCallExpression): Boolean =
        callType(expression)?.fqNameString == MUTABLE_ITERATOR_FQ_NAME &&
            isDirectReadOnlySourceIterator(expression, types)

    private fun isCollectionUseAllowed(element: KtElement): Boolean {
        val isAllowedScope = isPrivateAndLocalAllowed && isInPrivateOrLocalScope(element)
        return isAllowedScope || isInsideCollectionBuilder(element)
    }

    private fun callType(expression: KtCallExpression): KaType? = with(session) { expression.expressionType }

    private fun reportableCollectionType(expression: KtCallExpression): KaType? {
        val type = expression.takeUnless { isPrivateAndLocalAllowed && isInPrivateOrLocalScope(it) }
            ?.let(::callType)
            ?.takeIf(types::isMutableCollection)
            ?.takeUnless { isInsideCollectionBuilder(expression) || isRequiredByJava(expression) }
            ?: return null
        val covering = coveringResult(expression, type)
        val isReadOnly = isReadOnlySourceIterator(expression, type)
        val isCovered = covering != null && isResultCoverageActive(covering, type)
        // Accept a read-only iterator, so that its later uses aren't reported in its place.
        if (isReadOnly || isCovered) coveredCalls[expression] = true
        return type.takeIf { covering == null && !isReadOnly }
    }

    // A Java signature can ask for a mutable collection, as Android's `putStringArrayListExtra(String, ArrayList)`
    // does, and a call that builds one as that argument has nothing read-only to use in its place. A Java `List`
    // parameter takes a read-only list. A variable that holds the collection first is still reported.
    private fun isRequiredByJava(expression: KtCallExpression): Boolean {
        val result = generateSequence<KtExpression>(expression, flow::enclosingResult).lastOrNull()
        val (call, argument) = result?.argumentCall() ?: return false
        return session.requiresMutableJavaParameter(call, argument)
    }

    private fun coveringResult(expression: KtExpression, type: KaType): KtExpression? {
        val owner = nearestResultOwner(expression) ?: return null
        return generateSequence(owner) { current ->
            flow.enclosingResult(current)?.let(::nearestResultOwner)
        }.firstOrNull { result ->
            inferredMutableType(result) != null ||
                declaredResultType(result)?.takeUnless(candidates::isHidden)?.let { covers(it, type) } == true
        }
    }

    // Memoize the nearest enclosing expression that owns an inferred or declared result type,
    // avoiding quadratic enclosingResult walks across long receiver chains.
    private fun nearestResultOwner(start: KtExpression): KtExpression? {
        if (resultOwners.containsKey(start)) return resultOwners[start]
        val chain = generateSequence(start) { current ->
            if (isResultOwner(current) || resultOwners.containsKey(current)) null else flow.enclosingResult(current)
        }.toList()
        val last = chain.lastOrNull()
        val owner = when {
            last == null -> null
            resultOwners.containsKey(last) -> resultOwners[last]
            isResultOwner(last) -> last
            else -> null
        }
        chain.forEach { resultOwners[it] = owner }
        return owner
    }

    private fun isResultOwner(expression: KtExpression): Boolean =
        inferredDeclaration(expression) != null || declaredResultType(expression) != null

    private fun isResultCoverageActive(result: KtExpression, type: KaType): Boolean = when {
        suppressions.enclosesBinding(result) -> {
            false
        }

        declaredResultType(result)?.takeUnless(candidates::isHidden)?.let { covers(it, type) } == true -> {
            true
        }

        else -> {
            val declaration = inferredDeclaration(result)
            val value = KtPsiUtil.safeDeparenthesize(result)
            declaration != null &&
                (suppressions.appliesTo(declaration) || !suppressions.appliesTo(value, stopBefore = declaration))
        }
    }

    private fun expressionNode(
        expression: KtExpression,
        calls: Map<KtCallExpression, CollectionCandidates.Visibility>,
    ): Node<ValueOrigin> = when (expression) {
        is KtNameReferenceExpression -> {
            variableNode(expression)
        }

        is KtThisExpression -> {
            val receiver = with(session) { thisReceiverOwner(expression) }
            receiver?.let { receiverNode(it, isCollectionUseAllowed(expression)) } ?: Node(Kind.UNKNOWN)
        }

        is KtSuperExpression -> {
            binding(!isCollectionUseAllowed(expression))
        }

        else -> {
            nonReferenceExpressionNode(expression, calls)
        }
    }

    private fun nonReferenceExpressionNode(
        expression: KtExpression,
        calls: Map<KtCallExpression, CollectionCandidates.Visibility>,
    ): Node<ValueOrigin> {
        val isCastCovered = expression is KtBinaryExpressionWithTypeRHS && isReportedCast(expression)
        val isCallCovered = expression is KtCallExpression && expression in coveredCalls
        val isReadOnlyCall = expression is KtCallExpression && isReadOnlyIteratorCall(expression)
        val isCovered = isCastCovered || isCallCovered || isReadOnlyCall
        val res = if (isCovered) null else flow.result(expression)
        return if (isCovered || res?.kind == CollectionValueFlow.Kind.NO_VALUE) {
            Node(Kind.COVERED)
        } else {
            val isVisible = expression is KtCallExpression &&
                calls[expression] == CollectionCandidates.Visibility.VISIBLE
            Node(if (isVisible) Kind.CALL else Kind.ALL, res?.sources.orEmpty())
        }
    }

    private fun binding(isCovered: Boolean, origins: List<ValueOrigin> = emptyList()): Node<ValueOrigin> =
        if (isCovered) Node(Kind.COVERED) else Node(Kind.ALL, origins)

    private fun isReportedCast(expression: KtBinaryExpressionWithTypeRHS): Boolean =
        !isCollectionUseAllowed(expression) &&
            expression.right?.takeUnless { suppressions.appliesTo(it) }?.let(::typeOf) != null

    // A receiver is covered by its origin or by a mutable type reported on its declaration.
    private fun receiverNode(owner: KaSymbol, isUseAllowed: Boolean = false): Node<ValueOrigin> {
        val origin = flow.receiverOrigin(owner)
        val isDeclarationCovered = when (val psi = owner.psi?.takeUnless(suppressions::enclosesBinding)) {
            is KtFunctionLiteral -> {
                val receiverType = (owner as? KaFunctionSymbol)?.receiverParameter?.returnType
                val isMutableReceiver = receiverType != null && types.isMutableCollection(receiverType)
                psi.receiverTypeReference?.takeUnless(candidates::isHidden)?.let { typeOf(it) != null }
                    ?: (isMutableReceiver && origin == null && !isUseAllowed)
            }

            is KtCallableDeclaration -> {
                psi.receiverTypeReference?.takeUnless(candidates::isHidden)?.let(::typeOf) != null
            }

            is KtClassOrObject -> {
                psi.superTypeListEntries.any {
                    it.typeReference?.takeUnless(candidates::isHidden)?.let(::typeOf) != null
                }
            }

            else -> {
                false
            }
        }
        return binding(isDeclarationCovered, listOfNotNull(origin))
    }

    // A written or inferred type counts at its declaration, even when the reference is in a local scope.
    // Implicit bindings have no such reporting site and only count when they have no known forwarding origin.
    private fun variableNode(reference: KtNameReferenceExpression): Node<ValueOrigin> {
        val sharedReceiver = flow.sharedImplicitReceiver(reference)
        if (sharedReceiver != null) return Node(Kind.ALL, listOf(ValueOrigin.ImplicitReceiver(sharedReceiver)))
        val variable = with(session) { reference.resolveToCall()?.successfulVariableAccessCall()?.symbol }
        return if (variable == null) {
            Node(Kind.UNKNOWN)
        } else if (variable is KaBackingFieldSymbol) {
            val property = flow.propertyForSourceTracing(variable.owningProperty)
                ?.takeIf { it.containingFile == reference.containingFile }
            val initializer = property?.run { fieldDeclaration?.initializer ?: initializer }
            binding(isCoveredBackingField(variable), listOfNotNull(initializer?.let(ValueOrigin::Expression)))
        } else {
            val parameter = variable as? KaValueParameterSymbol
            val origins = parameter?.let(flow::parameterOrigins).orEmpty()
            val isDeclarationCovered = isCoveredVariable(variable, reference, origins)
            val property = flow.propertyForSourceTracing(variable)
                ?.takeIf { it.containingFile == reference.containingFile }
            val allOrigins = listOfNotNull(property?.let(ValueOrigin::Read)) + origins
            binding(isDeclarationCovered, allOrigins)
        }
    }

    private fun isCoveredVariable(
        variable: KaVariableSymbol,
        reference: KtNameReferenceExpression,
        origins: List<ValueOrigin>,
    ): Boolean {
        if (!types.isMutableCollection(variable.returnType)) return false
        val declaration = variable.psi
        val isReadOnlyIterator = declaration is KtProperty && isReadOnlyIteratorProperty(declaration)
        val parameter = variable as? KaValueParameterSymbol
        val binding = declaration ?: with(session) { parameter?.containingDeclaration?.psi }
        val isImplicitBindingCovered = origins.isEmpty() && variable !is KaPropertySymbol &&
            !isCollectionUseAllowed(reference)
        return if (isReadOnlyIterator) {
            true
        } else {
            binding?.let(suppressions::enclosesBinding) != true &&
                hasReportableDeclaration(declaration, isImplicitBindingCovered)
        }
    }

    // A reported initializer covers the property whatever it holds later. An accepted one isn't reported, so it covers
    // only itself: an assignment, an override, or a custom getter can still supply a mutable iterator.
    private fun isReadOnlyIteratorProperty(property: KtProperty): Boolean =
        readOnlyIteratorProperties.getOrPut(property) {
            property.declaredTypeReference == null &&
                returnTypeOf(property).fqNameString == MUTABLE_ITERATOR_FQ_NAME &&
                areReadOnlySourceIterators(flow.allReadSources(property))
        }

    private fun isReadOnlyIteratorField(property: KtProperty, type: KaType): Boolean =
        type.fqNameString == MUTABLE_ITERATOR_FQ_NAME &&
            readOnlyIteratorFields.getOrPut(property) {
                flow.backingFieldTypeReference(property) == null &&
                    areReadOnlySourceIterators(flow.allFieldSources(property))
            }

    private fun areReadOnlySourceIterators(sources: List<KtExpression>?): Boolean {
        val values = sources?.filterNot(flow::isNothingExpression).orEmpty()
        return values.isNotEmpty() && hasOnlyReadOnlyIteratorOrigins(values, flow, types)
    }

    private fun isCoveredBackingField(field: KaBackingFieldSymbol): Boolean {
        val type = field.returnType
        val property = (field.owningProperty.psi as? KtProperty)
            ?.takeIf { types.isMutableCollection(type) }
            ?: return false
        return isReadOnlyIteratorField(property, type) || hasReportableBackingField(property, type)
    }

    private fun hasReportableBackingField(property: KtProperty, type: KaType): Boolean {
        if (suppressions.enclosesBinding(property)) return false
        val initializer = property.fieldDeclaration?.initializer ?: property.initializer
        return flow.backingFieldTypeReference(property)?.let { covers(it, type) } == true ||
            initializer?.takeUnless { suppressions.suppressesPropertyValue(it, property) }
                ?.let(::inferredMutableType) != null
    }

    private fun hasReportableDeclaration(declaration: PsiElement?, isImplicitBindingCovered: Boolean): Boolean =
        when (declaration) {
            is KtProperty -> {
                val explicitType = declaration.declaredTypeReference
                if (explicitType != null) {
                    typeOf(explicitType) != null
                } else if (isIndirectDelegate(declaration)) {
                    checksSignature(declaration) && !isInsideCollectionBuilder(declaration)
                } else {
                    valueExpression(declaration)
                        ?.takeUnless { suppressions.suppressesPropertyValue(value = it, property = declaration) }
                        ?.let(::inferredMutableType) != null
                }
            }

            is KtParameter -> {
                parameterTypeCoverage(declaration, declaration.typeReference, isImplicitBindingCovered)
            }

            is KtDestructuringDeclarationEntry -> {
                val isInferredParameter = declaration.isInParameter && isImplicitBindingCovered
                parameterTypeCoverage(
                    declaration = declaration,
                    reference = declaration.typeReference,
                    fallback = isInferredParameter || reportableComponent(declaration) != null,
                )
            }

            else -> {
                isImplicitBindingCovered
            }
        }

    private fun parameterTypeCoverage(
        declaration: KtElement,
        reference: KtTypeReference?,
        fallback: Boolean,
    ): Boolean {
        val isHiddenType = reference != null && !suppressions.appliesTo(declaration) &&
            candidates.isHidden(reference)
        return reference?.takeUnless { isHiddenType }?.let { typeOf(it) != null } ?: fallback
    }

    private fun inferredDeclaration(value: KtExpression): KtCallableDeclaration? = when (val parent = value.parent) {
        is KtProperty -> parent.takeIf { it.declaredTypeReference == null }
        is KtNamedFunction -> parent.takeIf { it.name != null && it.typeReference == null && !it.hasBlockBody() }
        is KtPropertyAccessor -> parent.takeIf { it.isInferredExpressionGetter() }?.property
        is KtPropertyDelegate -> lazyProperty(value)?.takeIf { it.declaredTypeReference == null }
        else -> null
    }

    private fun returnTypeOf(declaration: KtCallableDeclaration): KaType = with(session) { declaration.returnType }

    private fun lazyProperty(value: KtExpression): KtProperty? =
        ((value.parent as? KtPropertyDelegate)?.parent as? KtProperty)
            ?.takeIf { flow.standardLazyDelegate(it) == value }

    // The type written where this expression becomes a declaration's value: a property, a parameter default, or the
    // result of a function or getter. A getter's type covers the backing initializer only if it can return `field`.
    private fun declaredResultType(value: KtExpression): KtTypeReference? = when (val declaration = value.parent) {
        is KtProperty -> declaration.takeIf { it.initializer == value }?.let(flow::backingFieldTypeReference)

        is KtBackingField -> declaration.takeIf { it.initializer == value }?.typeReference

        is KtParameter -> declaration.takeIf { it.defaultValue == value }?.typeReference

        is KtPropertyDelegate -> lazyProperty(value)?.typeReference

        is KtDelegatedSuperTypeEntry -> declaration.takeIf { it.delegateExpression == value }?.typeReference

        is KtReturnExpression -> declaration.takeIf { it.returnedExpression == value }
            ?.let(flow::returnTarget)
            ?.resultTypeReference()

        is KtDeclarationWithBody -> declaration.takeIf { it.bodyExpression == value && !it.hasBlockBody() }
            ?.resultTypeReference()

        else -> null
    }

    // The declaration's explicit type reference already reports this type, so don't report it twice.
    private fun covers(reference: KtTypeReference, type: KaType): Boolean = with(session) {
        val declared = typeOf(reference)
        declared != null && type.isSubtypeOf(declared)
    }

    private fun isInsideCollectionBuilder(element: KtElement): Boolean =
        generateSequence<PsiElement>(element) { it.parent }.zipWithNext().any { (child, parent) ->
            val function = (parent as? KtFunction)
                ?.takeIf { it.isFunctionValue && it.bodyExpression === child }
            function?.valueExpression?.argumentCall()?.let { (call, argument) ->
                builderArguments.getOrPut(function) {
                    session.resolvedFunction(call)?.fqNameString in BUILDER_FUNCTION_FQ_NAMES &&
                        session.isFunctionArgument(call, argument)
                }
            } == true
        }

    // A local function value exposes only the parts of its signature that stay mutable in the public result. A type
    // outside every slot, such as a destructured lambda parameter's entry, is a local binding.
    private fun isTypeUseAllowed(reference: KtTypeReference): Boolean {
        val function = reference.enclosingFunctionValueHeader() ?: return isInPrivateOrLocalScope(reference)
        val slots = exposedFunctionType(function.valueExpression)?.let { signatureSlots(function, it) }
        val slot = slots?.firstOrNull { (root, _) -> root.isAncestor(reference, strict = false) }
        return slot == null || !exposesTypeReference(slot.first, slot.second, reference)
    }

    private fun exposesTypeReference(root: KtTypeReference, exposed: KaType, reference: KtTypeReference): Boolean {
        val path = reference.pathFrom(root) ?: return false
        // A function value's vararg input has the written element type in its callable signature.
        val written = writtenType(root)
        val refType = writtenType(reference) as? KaClassType
        val implicit = refType?.let {
            types.implicitMutablePathsChecked(it, reference.writtenUserArgCount(), limit = MAX_COVERAGE_PATHS)
        }
        return written != null && types.exposesMutableAt(
            written = written,
            exposed = exposed,
            path = path,
            implicit = implicit?.paths.orEmpty(),
            isImplicitOverflow = implicit?.isBudgetExhausted == true,
        )
    }

    private fun exposedFunctionType(value: KtExpression): KaFunctionType? {
        if (exposedFunctionTypes.containsKey(value)) return exposedFunctionTypes[value]
        val chain = generateSequence(value) { current ->
            if (exposedFunctionTypes.containsKey(current)) {
                null
            } else {
                val result = generateSequence(current, flow::enclosingResult).lastOrNull() ?: current
                returningFunctionValue(result)?.valueExpression
            }
        }.toList()
        val last = chain.lastOrNull()
        val seed = last?.let(::rootExposedFunctionType)
        return chain.dropLast(1).asReversed().fold(seed) { acc, expression ->
            acc?.returnType.asFunctionType().also { exposedFunctionTypes[expression] = it }
        }
    }

    private fun rootExposedFunctionType(expression: KtExpression): KaFunctionType? =
        if (exposedFunctionTypes.containsKey(expression)) {
            exposedFunctionTypes[expression]
        } else {
            val result = generateSequence(expression, flow::enclosingResult).lastOrNull() ?: expression
            val declaration = when (val parent = result.parent) {
                is KtPropertyAccessor -> parent.takeIf { it.isInferredExpressionGetter() }?.property
                is KtPropertyDelegate -> lazyProperty(result)
                is KtCallableDeclaration -> parent
                else -> null
            }
            declaration?.takeIf(::checksSignature)
                ?.let { inferredDeclaration(result) }
                ?.let(::returnTypeOf)
                .asFunctionType()
                .also { exposedFunctionTypes[expression] = it }
        }

    // Reaching the body of a function value moves through its return type. Forwarding calls have already
    // been traversed by enclosingResult and leave the expected type at the current level.
    private fun returningFunctionValue(result: KtExpression): KtFunction? = when (val parent = result.parent) {
        is KtFunction -> parent.takeIf { it.bodyExpression == result && !it.hasBlockBody() }

        is KtReturnExpression -> parent.takeIf { it.returnedExpression == result }
            ?.let(flow::returnTarget) as? KtFunction

        else -> null
    }?.takeIf { it.isFunctionValue }

    // Keep every callable input position, including any implicit context, receiver, or value parameters.
    private fun signatureSlots(function: KtFunction, exposed: KaFunctionType): List<Pair<KtTypeReference, KaType>> {
        val symbol = with(session) { function.symbol } as? KaFunctionSymbol ?: return emptyList()
        val contexts = symbol.contextParameters.indices.map { index ->
            function.contextParameters.getOrNull(index)?.typeReference
        }
        val receiver = listOfNotNull(symbol.receiverParameter).map { function.receiverTypeReference }
        val roots = contexts + receiver + function.valueParameters.map { it.typeReference }
        val inputs = exposed.contextParameterTypes + listOfNotNull(exposed.receiverType) + exposed.parameterTypes
        val inputSlots = if (roots.size == inputs.size) roots.zip(inputs) else emptyList()
        return (inputSlots + (function.typeReference to exposed.returnType)).mapNotNull { (root, type) ->
            root?.let { it to type }
        }
    }
}

private fun isInPrivateOrLocalScope(element: PsiElement): Boolean {
    val isInScopeBody = element.parents.any { parent -> isLocalScopeContainer(parent, element) }
    if (isInScopeBody) return true
    val exposedConstructorProperty = element.parents.filterIsInstance<KtParameter>()
        .firstOrNull {
            it.hasValOrVar() && !it.isPrivate() && it.typeReference?.isAncestor(element, strict = false) == true
        }
        ?.ownerFunction as? KtPrimaryConstructor
    return element.parents.filterIsInstance<KtNamedDeclaration>()
        .any { it.isPrivate() && it != exposedConstructorProperty }
}

private fun isLocalScopeContainer(parent: PsiElement, element: PsiElement): Boolean = when (parent) {
    is KtBackingField -> true
    is KtClassOrObject -> parent.isLocal
    is KtDeclaration -> parent.scopeBody()?.isAncestor(element, strict = false) == true
    else -> false
}

// A named declaration outside every private declaration, local scope, and local class exposes its inferred type.
private fun isExposed(declaration: KtNamedDeclaration): Boolean =
    declaration.name != null && !declaration.isPrivate() && !isInPrivateOrLocalScope(declaration)

// Destructured lambda and loop parameters only read elements, like plain lambda and loop parameters.
private val KtDestructuringDeclarationEntry.isImplicitEntry: Boolean
    get() = typeReference == null && nameIdentifier?.text != "_" && !isInParameter

internal val KtDestructuringDeclarationEntry.isInParameter: Boolean
    get() = (parent as? KtDestructuringDeclaration)?.parent is KtParameter

private fun KtTypeReference.enclosingFunctionValueHeader(): KtFunction? = getStrictParentOfType<KtFunction>()
    ?.takeIf { it.isFunctionValue && it.bodyExpression?.isAncestor(this, strict = false) != true }

private val KtTypeReference.isInFunctionValueHeader: Boolean
    get() = enclosingFunctionValueHeader() != null

// Null when every argument counts as written. A type check or cast may omit all of its arguments, which Kotlin then
// infers from the subject, so they add no mutability of their own.
internal fun KtTypeReference.writtenUserArgCount(): Int? {
    val user = typeElement.unwrapNullable() as? KtUserType ?: return null
    val count = argumentTypeReferences().size
    val isInferredFromSubject = count == 0 && isTypeCheckOrCastTarget
    return if (user.referencedName == "_" || isInferredFromSubject) null else count
}

private val KtTypeReference.isTypeCheckOrCastTarget: Boolean
    get() = when (val owner = parent) {
        is KtBinaryExpressionWithTypeRHS -> owner.right == this
        is KtIsExpression -> owner.typeReference == this
        is KtWhenConditionIsPattern -> owner.typeReference == this
        else -> false
    }

private fun KtPropertyAccessor.isInferredExpressionGetter(): Boolean =
    isGetter && !hasBlockBody() && typeReference == null &&
        property.typeReference == null && property.initializer == null

private fun PsiElement.resultTypeReference(): KtTypeReference? = when (this) {
    is KtNamedFunction -> typeReference
    is KtPropertyAccessor -> takeIf { it.isGetter }?.run { typeReference ?: property.typeReference }
    else -> null
}

private fun KtDeclaration.scopeBody(): PsiElement? = when (this) {
    is KtDeclarationWithBody -> bodyExpression
    is KtAnonymousInitializer -> body
    else -> null
}

private fun KaType?.asFunctionType(): KaFunctionType? = when (this) {
    is KaFunctionType -> this
    is KaFlexibleType -> lowerBound.asFunctionType()
    is KaDefinitelyNotNullType -> original.asFunctionType()
    else -> null
}

private fun KtTypeReference.argumentIndex(argument: KtTypeReference): Int = argumentTypeReferences().indexOf(argument)

// Match `KaClassType.typeArguments` (inner-to-outer qualifiers) and `KaFunctionType.typeArguments` (context
// parameters before receiver, value parameters, and return type).
internal fun KtTypeReference.argumentTypeReferences(): List<KtTypeReference?> =
    when (val inner = typeElement.unwrapNullable()) {
        is KtUserType -> generateSequence(inner) { it.qualifier }.flatMap { it.typeArgumentsAsTypes }.toList()
        is KtFunctionType -> contextParameterList().contextTypeReferences() + inner.typeArgumentsAsTypes
        else -> inner?.typeArgumentsAsTypes.orEmpty()
    }

private tailrec fun KtTypeElement?.unwrapNullable(): KtTypeElement? =
    if (this is KtNullableType) innerType.unwrapNullable() else this

private fun KtTypeReference.contextParameterList(): KtContextParameterList? =
    modifierList?.contextParameterList ?: generateSequence(typeElement) { (it as? KtNullableType)?.innerType }
        .filterIsInstance<KtNullableType>()
        .firstNotNullOfOrNull { it.modifierList?.contextParameterList }

private fun KtContextParameterList?.contextTypeReferences(): List<KtTypeReference?> =
    this?.children.orEmpty().mapNotNull { child ->
        when (child) {
            is KtContextReceiver -> child.typeReference()
            is KtParameter -> child.typeReference
            else -> null
        }
    }

// The caller selects an ancestor signature root. A reference outside every type argument has no path to it.
private fun KtTypeReference.pathFrom(root: KtTypeReference): List<Int>? {
    val descendants = generateSequence(this) { it.getStrictParentOfType<KtTypeReference>() }.takeWhile { it != root }
    return (descendants + root)
        .zipWithNext { argument, parent -> parent.argumentIndex(argument) }
        .toList()
        .asReversed()
        .takeIf { path -> path.all { it >= 0 } }
}

private val KtTypeReference.varargParameter: KtParameter?
    get() = (parent as? KtParameter)?.takeIf {
        it.typeReference == this && it.ownerFunction != null && it.hasModifier(KtTokens.VARARG_KEYWORD)
    }

// A type written inside, rather than as, the type of an anonymous function's context parameter.
private val KtTypeReference.isNestedInFunctionValueContext: Boolean
    get() = parents.filterIsInstance<KtParameter>().any { parameter ->
        parameter.isContextParameter &&
            parameter.typeReference?.isAncestor(this, strict = true) == true &&
            parameter.getStrictParentOfType<KtFunction>()?.isFunctionValue == true
    }

// Follow forwarding calls, branches, `by lazy`, and inferred `val` reads to verify that every reachable origin
// of an inferred `MutableIterator` is a non-mutable Java `Iterable.iterator()` call.
@Suppress("AvoidMutableCollections")
private fun hasOnlyReadOnlyIteratorOrigins(
    roots: List<KtExpression>,
    flow: CollectionValueFlow,
    types: CollectionTypes,
): Boolean {
    val queue = ArrayDeque<ValueOrigin>(roots.map(ValueOrigin::Expression))
    val seen = mutableSetOf<ValueOrigin>()
    val verified = mutableSetOf<ValueOrigin>()
    while (queue.isNotEmpty()) {
        val origin = queue.removeFirst()
        if (!seen.add(origin)) continue
        if (origin is ValueOrigin.Expression && isDirectReadOnlySourceIterator(origin.expression, types)) {
            verified.add(origin)
        } else {
            val next = nextIteratorOrigins(origin, flow) ?: return false
            queue.addAll(next)
        }
    }
    return verified.isNotEmpty()
}

private fun isDirectReadOnlySourceIterator(expression: KtExpression, types: CollectionTypes): Boolean {
    val source = with(types.session) {
        KtPsiUtil.deparenthesize(expression)?.resolveToCall()?.successfulFunctionCallOrNull()
            ?.takeIf { isJavaIterator(it.symbol) }
            ?.dispatchReceiver
            ?.type
    }
    return source != null && !types.isMutableCollection(source)
}

private fun nextIteratorOrigins(origin: ValueOrigin, flow: CollectionValueFlow): List<ValueOrigin>? = when (origin) {
    ValueOrigin.Unknown -> null
    is ValueOrigin.ImplicitReceiver -> flow.receiverOrigin(origin.owner)?.let(::listOf)
    is ValueOrigin.Read -> readPropertyIteratorOrigins(origin.property, flow)
    is ValueOrigin.Expression -> expressionIteratorOrigins(origin.expression, flow)
}

private fun readPropertyIteratorOrigins(property: KtProperty, flow: CollectionValueFlow): List<ValueOrigin>? {
    if (property.declaredTypeReference != null) return null
    val rawSources = flow.propertyReadSources(property)
    val sources = rawSources.filterNot(flow::isNothingExpression)
    return when {
        sources.isNotEmpty() -> sources.map(ValueOrigin::Expression)
        rawSources.isNotEmpty() -> emptyList()
        else -> null
    }
}

private fun expressionIteratorOrigins(expression: KtExpression, flow: CollectionValueFlow): List<ValueOrigin>? = when {
    flow.isNothingExpression(expression) -> {
        emptyList()
    }

    expression is KtNameReferenceExpression -> {
        referenceIteratorOrigins(expression, flow)
    }

    expression is KtThisExpression -> {
        with(flow.session) { thisReceiverOwner(expression) }?.let { listOf(ValueOrigin.ImplicitReceiver(it)) }
    }

    else -> {
        compositeIteratorOrigins(expression, flow)
    }
}

private fun referenceIteratorOrigins(
    reference: KtNameReferenceExpression,
    flow: CollectionValueFlow,
): List<ValueOrigin>? {
    val sharedReceiver = flow.sharedImplicitReceiver(reference)
    if (sharedReceiver != null) return listOf(ValueOrigin.ImplicitReceiver(sharedReceiver))
    val variable = with(flow.session) { reference.resolveToCall()?.successfulVariableAccessCall()?.symbol }
    val next = if (variable == null) {
        emptyList()
    } else if (variable is KaBackingFieldSymbol) {
        val property = (variable.owningProperty.psi as? KtProperty)
            ?.takeIf { flow.backingFieldTypeReference(it) == null }
        property?.let(flow::allFieldSources).orEmpty().map(ValueOrigin::Expression)
    } else {
        val paramOrigins = (variable as? KaValueParameterSymbol)
            ?.takeIf { (it.psi as? KtParameter)?.typeReference == null }
            ?.let(flow::parameterOrigins)
            .orEmpty()
        val property = flow.propertyForSourceTracing(variable)
            ?.takeIf { it.containingFile == reference.containingFile }
        listOfNotNull(property?.let(ValueOrigin::Read)) + paramOrigins
    }
    return next.takeIf { it.isNotEmpty() }
}

private fun compositeIteratorOrigins(expression: KtExpression, flow: CollectionValueFlow): List<ValueOrigin>? {
    val result = flow.result(expression)
    val isIdentityView = result.kind == CollectionValueFlow.Kind.VIEW && flow.isIdentityReceiverSelector(expression)
    val isForwarding = result.kind in ITERATOR_FORWARDING_KINDS || isIdentityView
    return when {
        result.kind == CollectionValueFlow.Kind.NO_VALUE -> emptyList()
        isForwarding && result.sources.isNotEmpty() -> result.sources
        else -> null
    }
}

private const val MUTABLE_ITERATOR_FQ_NAME = "kotlin.collections.MutableIterator"

private val ITERATOR_FORWARDING_KINDS = setOf(
    CollectionValueFlow.Kind.WRAPPER,
    CollectionValueFlow.Kind.BRANCHES,
    CollectionValueFlow.Kind.SELECTOR,
    CollectionValueFlow.Kind.CALLBACK,
)

private val BUILDER_FUNCTION_FQ_NAMES = setOf(
    "kotlin.collections.buildList",
    "kotlin.collections.buildSet",
    "kotlin.collections.buildMap",
    "kotlinx.collections.immutable.mutate",
)

// Whether the parameter that `argument` is passed for is definitely a mutable collection on a Java declaration
// (including a Java subclass specializing a generic Java base class, or a Java method overridden in Kotlin).
// Reading from Java-owned symbols ensures a Kotlin subclass specializing a generic Java class
// (`class Box : JavaBox<ArrayList<String>>()`) does not count as Java-required. A Java subclass that specializes a
// generic Kotlin class owns the inherited function too, so the declaration that it was made from has to be Java.
private fun KaSession.requiresMutableJavaParameter(call: KtCallExpression, argument: KtValueArgument): Boolean {
    val resolved = resolvedFunctionCall(call) ?: return false
    val bound = argument.getArgumentExpression()?.let { resolved.valueArgumentMapping[it]?.symbol }
    val index = bound?.run { resolved.symbol.valueParameters.indexOf(this).takeIf { it >= 0 } }
    val symbol = resolved.symbol
    val javaDeclarations = index?.let {
        (sequenceOf(symbol) + symbol.allOverriddenSymbols)
            .filter { candidate ->
                val isJavaOwned = candidate.origin in JAVA_ORIGINS ||
                    candidate.containingDeclaration?.origin in JAVA_ORIGINS
                isJavaOwned && candidate.fakeOverrideOriginal.origin in JAVA_ORIGINS
            }
            .filterIsInstance<KaFunctionSymbol>()
    }
    return index != null && javaDeclarations?.any { owner ->
        owner.valueParameters.getOrNull(index)?.run { isDefinitelyMutableCollection(returnType) } == true
    } == true
}
