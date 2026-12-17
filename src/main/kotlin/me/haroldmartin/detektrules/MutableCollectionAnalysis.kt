@file:OptIn(KaExperimentalApi::class)
@file:Suppress("TooManyFunctions")

package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaBackingFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeArgumentWithVariance
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypePointer
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.analysis.api.types.buildSubstitutor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.psi.KtAnnotatedExpression
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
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
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSuperExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.types.Variance
import java.util.IdentityHashMap

// The rule's reporting decisions for a single file. Each value is reported where it is made, declared, or cast,
// and an expression whose value can only be one of those is not reported again. Each entry point returns the
// rendered mutable type to report, or null.
internal class MutableCollectionAnalysis(
    private val session: KaSession,
    private val isPrivateAndLocalAllowed: Boolean,
    private val suppressions: MutableCollectionSuppressions,
) {
    private val flow = CollectionValueFlow(session)

    @Suppress("AvoidMutableCollections")
    private val annotationTypes = IdentityHashMap<KtTypeReference, KaType?>()

    @Suppress("AvoidMutableCollections")
    private val coveredSources = IdentityHashMap<KtCallExpression, Boolean>()

    private val callTypes = CallTypeCache()

    fun reportableCallType(expression: KtCallExpression): String? = resolveCallType(expression)?.let(::render)

    fun reportableInferredType(value: KtExpression): String? = inferredMutableType(value)?.let(::render)

    fun reportableExposedReturn(function: KtFunction): String? {
        val isUntypedValue = isPrivateAndLocalAllowed && function.isFunctionValue && function.typeReference == null
        val returnType = function.takeIf { isUntypedValue }?.let { exposedFunctionType(it.valueExpression)?.returnType }
        return returnType?.takeIf(::isMutableCollection)?.let(::render)
    }

    fun reportableType(reference: KtTypeReference): String? = typeOf(reference)?.let(::render)

    fun reportableComponentType(entry: KtDestructuringDeclarationEntry): String? =
        reportableComponent(entry)?.let(::render)

    // The expression a property's value comes from: its initializer, a `by lazy { ... }` delegate, or its getter's
    // body.
    fun valueExpression(property: KtProperty): KtExpression? =
        property.initializer ?: session.standardLazyDelegate(property) ?: property.getter?.bodyExpression

    private fun render(type: KaType): String = with(session) {
        type.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
    }

    private fun renderQualified(type: KaType): String = with(session) {
        type.render(KaTypeRendererForSource.WITH_QUALIFIED_NAMES, Variance.INVARIANT)
    }

    private fun typeOf(reference: KtTypeReference): KaType? = writtenType(reference)
        ?.takeIf(::isMutableCollection)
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
            annotationType(annotation, reference)
        } else {
            val type = resolvedType(enclosing)?.lowerBoundIfFlexible()
            val written = type?.abbreviation ?: type as? KaClassType
            written?.argumentType(enclosing.argumentIndex(reference))
        }
    }

    // Resolve the annotation in the original lexical context, where imports and enclosing type parameters apply.
    // Its type arguments are metadata and have no exposed position in allowPrivateAndLocal mode.
    private fun annotationType(annotation: KtAnnotationEntry, reference: KtTypeReference): KaType? = when {
        isPrivateAndLocalAllowed || annotation.typeArguments.isEmpty() -> {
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
        with(session) { entry.returnType }.takeIf { isMutableCollection(it) }

    private fun reportableComponent(entry: KtDestructuringDeclarationEntry): KaType? {
        val isImplicitEntry = entry.typeReference == null && entry.nameIdentifier?.text != "_" && !entry.isInParameter
        if (!isImplicitEntry || isCollectionUseAllowed(entry)) return null
        return componentType(entry)
    }

    private fun inferredMutableType(value: KtExpression): KaType? {
        val declaration = inferredDeclaration(value) ?: return null
        val isAllowedScope = isPrivateAndLocalAllowed && !isExposed(declaration) && isInPrivateOrLocalScope(value)
        return returnTypeOf(declaration).takeIf(::isMutableCollection)
            ?.takeUnless { isAllowedScope || isInsideCollectionBuilder(value) }
    }

    private fun isCollectionUseAllowed(element: KtElement): Boolean {
        val isAllowedScope = isPrivateAndLocalAllowed && isInPrivateOrLocalScope(element)
        return isInsideCollectionBuilder(element) || isAllowedScope
    }

    private fun resolveCallType(expression: KtCallExpression): KaType? = callTypes.resolve(expression) {
        reportableCollectionType(this)?.takeUnless { isCoveredBySource(this) }
    }

    private fun reportableCollectionType(expression: KtCallExpression): KaType? {
        val type = with(session) { expression.expressionType }
            ?.takeIf { isMutableCollection(it) && !isCollectionUseAllowed(expression) }
            ?: return null
        val isCoveredByResult = generateSequence<KtExpression>(expression, flow::enclosingResult).any { result ->
            inferredMutableType(result) != null ||
                declaredResultType(result)?.let { covers(it, type) } == true
        }
        return type.takeUnless { isCoveredByResult }
    }

    // A call that shares its receiver or returns a lambda's result is covered only when every possible source
    // value is already reported.
    private fun isCoveredBySource(expression: KtCallExpression): Boolean =
        coveredSources.getOrPut(expression) { computeCoveredBySource(expression) }

    private fun computeCoveredBySource(expression: KtCallExpression): Boolean {
        val lambdaResults = flow.returnedLambdaResults(expression)
        return when {
            flow.hasOpaqueResultCallback(expression) -> {
                false
            }

            lambdaResults.isEmpty() -> {
                flow.sharesReceiver(expression) && isCallReceiverCovered(expression, emptySet())
            }

            else -> {
                allBranchesCovered(lambdaResults, emptySet()) &&
                    flow.nonLambdaResultOrigin(expression)?.let { isCoveredOrigin(it, emptySet()) } != false
            }
        }
    }

    private fun isCallReceiverCovered(expression: KtCallExpression, visited: Set<KtExpression>): Boolean =
        expression.getQualifiedExpressionForSelector()?.run { isCoveredExpression(receiverExpression, visited) }
            ?: (flow.sharedImplicitReceiver(expression)?.let { isReportedReceiver(it, visited) } == true)

    private fun isCoveredCall(expression: KtCallExpression): Boolean {
        val hasVisibleFinding = resolveCallType(expression) != null && !suppressions.appliesTo(expression)
        return hasVisibleFinding || isCoveredBySource(expression)
    }

    // Every non-Nothing value that this expression can produce is already reported at its creation, declaration,
    // or cast site. Suppression affects coverage at that source, while wrappers and uses still follow their origins.
    @Suppress("CyclomaticComplexMethod")
    private fun isCoveredExpression(expression: KtExpression, visited: Set<KtExpression>): Boolean {
        if (expression in visited) return false
        val next = visited + expression
        return when (expression) {
            is KtParenthesizedExpression,
            is KtAnnotatedExpression,
            is KtLabeledExpression,
            -> KtPsiUtil.deparenthesizeOnce(expression)
                ?.takeUnless { it == expression }
                ?.let { isCoveredExpression(it, next) } == true

            is KtPostfixExpression -> isCoveredNotNull(expression, next)

            is KtBlockExpression -> expression.statements.lastOrNull()?.let { isCoveredExpression(it, next) } == true

            is KtBinaryExpressionWithTypeRHS -> isReportedCast(expression) || isCoveredExpression(expression.left, next)

            is KtBinaryExpression -> isCoveredElvis(expression, next)

            is KtIfExpression -> allBranchesCovered(listOfNotNull(expression.then, expression.`else`), next)

            is KtWhenExpression -> allBranchesCovered(expression.entries.mapNotNull { it.expression }, next)

            is KtTryExpression -> allBranchesCovered(
                listOf(expression.tryBlock) + expression.catchClauses.mapNotNull { it.catchBody },
                next,
            )

            is KtQualifiedExpression -> isCoveredQualified(expression, next)

            is KtCallExpression -> isCoveredCall(expression)

            is KtThisExpression -> with(session) { thisReceiverOwner(expression) }
                ?.let { isReportedReceiver(it, next, isUseAllowed = isCollectionUseAllowed(expression)) } == true

            is KtSuperExpression -> !isCollectionUseAllowed(expression)

            is KtNameReferenceExpression -> isCoveredValue(expression, next)

            else -> false
        }
    }

    private fun isCoveredNotNull(expression: KtPostfixExpression, visited: Set<KtExpression>): Boolean =
        expression.operationToken == KtTokens.EXCLEXCL &&
            expression.baseExpression?.let { isCoveredExpression(it, visited) } == true

    private fun isCoveredElvis(expression: KtBinaryExpression, visited: Set<KtExpression>): Boolean =
        expression.operationToken == KtTokens.ELVIS &&
            allBranchesCovered(listOfNotNull(expression.left, expression.right), visited)

    private fun isReportedCast(expression: KtBinaryExpressionWithTypeRHS): Boolean =
        !isCollectionUseAllowed(expression) &&
            expression.right?.takeUnless { suppressions.appliesTo(it) }?.let(::typeOf) != null

    private fun allBranchesCovered(branches: List<KtExpression>, visited: Set<KtExpression>): Boolean {
        val active = branches.filterNot(::isNothingExpression)
        return active.isNotEmpty() && active.all { isCoveredExpression(it, visited) }
    }

    private fun isNothingExpression(expression: KtExpression): Boolean = with(session) {
        val type = expression.expressionType ?: return false
        val isNullableNothing = type.isMarkedNullable && type.withNullability(false).isNothingType
        type.isNothingType || isNullableNothing
    }

    private fun isCoveredQualified(expression: KtQualifiedExpression, visited: Set<KtExpression>): Boolean {
        val selector = expression.selectorExpression ?: return false
        return when {
            selector is KtCallExpression -> isCoveredCall(selector)
            flow.sharesReceiver(selector) -> isCoveredExpression(expression.receiverExpression, visited)
            selector is KtNameReferenceExpression -> isCoveredValue(selector, visited)
            else -> false
        }
    }

    private fun isCoveredOrigin(origin: CollectionValueFlow.ValueOrigin, visited: Set<KtExpression>): Boolean =
        when (origin) {
            is CollectionValueFlow.ValueOrigin.Expression -> isCoveredExpression(origin.expression, visited)
            is CollectionValueFlow.ValueOrigin.ImplicitReceiver -> isReportedReceiver(origin.owner, visited)
            CollectionValueFlow.ValueOrigin.Unknown -> false
        }

    // A receiver is covered by its origin or by a mutable type reported on its declaration.
    private fun isReportedReceiver(
        owner: KaSymbol,
        visited: Set<KtExpression>,
        isUseAllowed: Boolean = false,
    ): Boolean {
        val origin = flow.receiverOrigin(owner)
        val isDeclarationCovered = when (val psi = owner.psi?.takeUnless(suppressions::enclosesBinding)) {
            is KtFunctionLiteral -> {
                psi.receiverTypeReference?.let { typeOf(it) != null }
                    ?: (origin == null && !isUseAllowed)
            }

            is KtCallableDeclaration -> {
                psi.receiverTypeReference?.let(::typeOf) != null
            }

            is KtClassOrObject -> {
                psi.superTypeListEntries.any { it.typeReference?.let(::typeOf) != null }
            }

            else -> {
                false
            }
        }
        return isDeclarationCovered || origin?.let { isCoveredOrigin(it, visited) } == true
    }

    // A written or inferred type counts at its declaration, even when the reference is in a local scope.
    // Implicit bindings have no such reporting site and only count when they have no known forwarding origin.
    private fun isCoveredValue(reference: KtNameReferenceExpression, visited: Set<KtExpression>): Boolean {
        val variable = with(session) { reference.resolveToCall()?.successfulVariableAccessCall()?.symbol }
            ?: return false
        val parameter = variable as? KaValueParameterSymbol
        val origin = parameter?.let(flow::parameterOrigin)
        val declaration = variable.psi
        val binding = declaration ?: with(session) { parameter?.containingDeclaration?.psi }
        val isImplicitBindingCovered = origin == null && variable !is KaPropertySymbol &&
            !isCollectionUseAllowed(reference)
        val isDeclarationCovered = isMutableCollection(variable.returnType) &&
            binding?.let(suppressions::enclosesBinding) != true &&
            hasReportableDeclaration(declaration, isImplicitBindingCovered)
        return isDeclarationCovered || isCoveredPropertyValue(declaration, visited) ||
            origin?.let { isCoveredOrigin(it, visited) } == true
    }

    // A `val` whose own finding is suppressed or hidden still holds its value, which may be covered at its source. A
    // `var` can be reassigned, and a getter that reads `field` can return another value, so neither follows its
    // initializer.
    private fun isCoveredPropertyValue(declaration: PsiElement?, visited: Set<KtExpression>): Boolean =
        (declaration as? KtProperty)?.takeIf { !it.isVar && (it.initializer == null || it.getter?.hasBody() != true) }
            ?.let(::valueExpression)
            ?.let { isCoveredExpression(it, visited) } == true

    private fun hasReportableDeclaration(declaration: PsiElement?, isImplicitBindingCovered: Boolean): Boolean =
        when (declaration) {
            is KtProperty -> {
                val explicitType = declaration.declaredTypeReference
                if (explicitType != null) {
                    typeOf(explicitType) != null
                } else {
                    valueExpression(declaration)
                        ?.takeUnless { suppressions.suppressesPropertyValue(value = it, property = declaration) }
                        ?.let(::inferredMutableType) != null
                }
            }

            is KtParameter -> {
                declaration.typeReference?.let { typeOf(it) != null } ?: isImplicitBindingCovered
            }

            is KtDestructuringDeclarationEntry -> {
                val isInferredParameter = declaration.isInParameter && isImplicitBindingCovered
                declaration.typeReference?.let { typeOf(it) != null }
                    ?: (isInferredParameter || reportableComponent(declaration) != null)
            }

            else -> {
                isImplicitBindingCovered
            }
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
            ?.takeIf { session.standardLazyDelegate(it) == value }

    // The type written where this expression becomes a declaration's value: a property, a parameter default, or the
    // result of a function or getter. A getter's type covers the backing initializer only if it can return `field`.
    private fun declaredResultType(value: KtExpression): KtTypeReference? = when (val declaration = value.parent) {
        is KtProperty -> declaration.takeIf { it.initializer == value }?.let { property ->
            property.typeReference ?: property.getter?.takeIf(::returnsField)?.typeReference
        }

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

    private fun returnsField(getter: KtPropertyAccessor): Boolean = flow.resultExpressions(getter).asSequence()
        .flatMap(flow::valueSources)
        .filterIsInstance<KtNameReferenceExpression>()
        .any { reference ->
            with(session) { reference.resolveToCall()?.successfulVariableAccessCall()?.symbol } is KaBackingFieldSymbol
        }

    // The declaration's explicit type reference already reports this type, so don't report it twice.
    private fun covers(reference: KtTypeReference, type: KaType): Boolean = with(session) {
        val declared = typeOf(reference)
        declared != null && type.isSubtypeOf(declared)
    }

    private fun isInsideCollectionBuilder(element: KtElement): Boolean = element.parents
        .filterIsInstance<KtFunction>()
        .filter { it.isFunctionValue && it.bodyExpression?.isAncestor(element, strict = false) == true }
        .any { function ->
            function.valueExpression.argumentCall()?.let { (call, argument) ->
                session.resolvedFunction(call)?.fqNameString in BUILDER_FUNCTION_FQ_NAMES &&
                    session.isFunctionArgument(call, argument)
            } == true
        }

    // Flexible (platform) types from Java interop count only when both bounds are definitely mutable.
    private fun isMutableCollection(type: KaType): Boolean = when (type) {
        is KaFlexibleType -> isMutableCollection(type.lowerBound) && isMutableCollection(type.upperBound)
        is KaIntersectionType -> type.conjuncts.any(::isMutableCollection)
        is KaDefinitelyNotNullType -> isMutableCollection(type.original)
        else -> type.hasMutableCollectionClassifier || hasMutableCollectionSupertype(type)
    }

    private fun hasMutableCollectionSupertype(type: KaType): Boolean = with(session) {
        type.allSupertypes.any { it.lowerBoundIfFlexible().hasMutableCollectionClassifier }
    }

    // A local function value exposes only the parts of its signature that stay mutable in the public result. A type
    // outside every slot, such as a destructured lambda parameter's entry, is a local binding.
    private fun isTypeUseAllowed(reference: KtTypeReference): Boolean {
        val function = reference.getStrictParentOfType<KtFunction>()
            ?.takeIf { it.isFunctionValue && it.bodyExpression?.isAncestor(reference, strict = false) != true }
            ?: return isInPrivateOrLocalScope(reference)
        val slots = exposedFunctionType(function.valueExpression)?.let { signatureSlots(function, it) }
        val slot = slots?.firstOrNull { (root, _) -> root.isAncestor(reference, strict = false) }
        return slot == null || !exposesTypeReference(slot.first, slot.second, reference)
    }

    private fun exposesTypeReference(root: KtTypeReference, exposed: KaType, reference: KtTypeReference): Boolean {
        val path = reference.pathFrom(root) ?: return false
        // A function value's vararg input has the written element type in its callable signature.
        return writtenType(root)?.let { written ->
            expandedPaths(written, path).any { exposesMutable(written, exposed, it) }
        } == true
    }

    private fun exposedFunctionType(value: KtExpression): KaFunctionType? {
        val result = generateSequence(value, flow::enclosingResult).lastOrNull() ?: value
        val outerFunction = returningFunctionValue(result)
        if (outerFunction != null) {
            return exposedFunctionType(outerFunction.valueExpression)?.returnType.asFunctionType()
        }
        val declaration = when (val parent = result.parent) {
            is KtPropertyAccessor -> parent.takeIf { it.isInferredExpressionGetter() }?.property
            is KtPropertyDelegate -> lazyProperty(result)
            is KtNamedDeclaration -> parent
            else -> null
        }
        return inferredDeclaration(result)?.let(::returnTypeOf).asFunctionType()
            ?.takeIf { declaration?.let(::isExposed) == true }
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

    // Convert a path through written type arguments to paths through the expanded semantic type. An alias's
    // parameter can occur at several positions in its expansion or can disappear entirely.
    private fun expandedPaths(type: KaType, path: List<Int>): List<List<Int>> {
        val index = path.firstOrNull() ?: return listOf(emptyList())
        val expanded = with(session) { type.lowerBoundIfFlexible() }
        val written = expanded.abbreviation ?: expanded as? KaClassType
        val argument = written?.argumentType(index)
        return argument?.let {
            expandedArgumentPaths(written = written, argument = it, index = index, suffix = path.drop(1))
        }.orEmpty()
    }

    private fun expandedArgumentPaths(
        written: KaClassType,
        argument: KaType,
        index: Int,
        suffix: List<Int>,
    ): List<List<Int>> {
        val alias = written.symbol as? KaTypeAliasSymbol
        val prefixes = alias?.let { aliasExpandedPaths(it, index) } ?: listOf(listOf(index))
        val suffixes = expandedPaths(argument, suffix)
        return prefixes.flatMap { prefix -> suffixes.map { prefix + it } }
    }

    private fun aliasExpandedPaths(alias: KaTypeAliasSymbol, index: Int): List<List<Int>> =
        alias.typeParameters.getOrNull(index)?.let { alias.expandedType.pathsTo(it) }.orEmpty()

    private fun exposesMutable(
        written: KaType,
        exposed: KaType,
        path: List<Int>,
        visited: Set<ExposureState> = emptySet(),
    ): Boolean {
        val index = path.firstOrNull() ?: return isMutableCollection(exposed)
        val state = ExposureState(
            written = renderQualified(written),
            target = renderQualified(exposed),
            path = path,
            isTemplate = false,
        )
        return if (state in visited) {
            false
        } else {
            val nextVisited = visited + state
            val unwrapped = exposed.unwrap()
            val hasMutableBound = (unwrapped is KaCapturedType || unwrapped is KaTypeParameterType) &&
                with(session) { unwrapped.directSupertypes.toList() }.any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, visited = nextVisited)
                }
            val suffix = path.drop(1)
            hasMutableBound || written.classTypes().any { source ->
                exposed.classTypes().any { target ->
                    alignedPathExposesMutable(
                        written = source,
                        exposed = target,
                        path = listOf(index) + suffix,
                        visited = nextVisited,
                    )
                }
            }
        }
    }

    private fun alignedPathExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        visited: Set<ExposureState>,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val suffix = path.drop(1)
        return if (written.classId == exposed.classId) {
            sameClassifierExposesMutable(
                written = written,
                exposed = exposed,
                path = path,
                visited = visited,
            )
        } else {
            val wider = written.supertypeWithClassifier(exposed.classId)
            if (wider == null) {
                // A callback input can narrow. Follow the written argument through the exposed class's declaration.
                narrowedPathExposesMutable(written = written, exposed = exposed, path = path, visited = visited)
            } else {
                written.widenedArgumentPaths(exposed.classId, index).any { prefix ->
                    exposesMutable(
                        written = wider,
                        exposed = exposed,
                        path = prefix + suffix,
                        visited = visited,
                    )
                }
            }
        }
    }

    private fun sameClassifierExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        visited: Set<ExposureState>,
    ): Boolean {
        val index = path.firstOrNull()
        val argument = index?.let(written::argumentType) ?: return false
        val suffix = path.drop(1)
        return when (val projection = exposed.allTypeArguments.getOrNull(index)) {
            is KaStarTypeProjection -> starArgumentBounds(exposed, index).any { bound ->
                exposesMutable(written = argument, exposed = bound, path = suffix, visited = visited)
            }

            is KaTypeArgumentWithVariance -> exposesMutable(
                written = argument,
                exposed = projection.type,
                path = suffix,
                visited = visited,
            )

            null -> false
        }
    }

    private fun starArgumentBounds(exposed: KaClassType, index: Int): List<KaType> = with(session) {
        val template = exposed.symbol.defaultType as? KaClassType ?: return emptyList()
        val parameter = (template.argumentType(index)?.unwrap() as? KaTypeParameterType)?.symbol ?: return emptyList()
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val substitutor = buildSubstitutor {
            template.qualifiers.forEach { qualifier ->
                val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
                qualifier.typeArguments.zip(projections).forEach { (paramProjection, actualProjection) ->
                    val paramSymbol = (paramProjection.type?.unwrap() as? KaTypeParameterType)?.symbol
                    val actualType = actualProjection.type
                    if (paramSymbol != null && actualType != null) substitution(paramSymbol, actualType)
                }
            }
        }
        parameter.upperBounds.map { substitutor.substitute(it) }
    }

    // Project the occurrence before substituting actual types. A fixed supertype argument has no dependency on
    // the written argument, even if the two types are equal.
    private fun KaClassType.widenedArgumentPaths(superclass: ClassId, index: Int): List<List<Int>> {
        val template = with(session) { symbol.defaultType as? KaClassType }
        val parameter = template?.argumentType(index) as? KaTypeParameterType ?: return emptyList()
        return template.supertypeWithClassifier(superclass)?.pathsTo(parameter.symbol).orEmpty()
    }

    // Check the exposed declaration's generic supertype for dependencies on its own and enclosing type parameters.
    private fun narrowedPathExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        path: List<Int>,
        visited: Set<ExposureState>,
    ): Boolean {
        val template = with(session) { exposed.symbol.defaultType as? KaClassType }
        val supertype = template?.supertypeWithClassifier(written.classId) ?: return false
        val exposedQualifiers = exposed.qualifiers.associateBy { it.symbol }
        val arguments = template.qualifiers.flatMap { qualifier ->
            val projections = exposedQualifiers[qualifier.symbol]?.typeArguments.orEmpty()
            qualifier.typeArguments.zip(projections) { parameter, projection ->
                (parameter.type?.unwrap() as? KaTypeParameterType)?.let { it.symbol to projection }
            }.filterNotNull()
        }.toMap()
        // The instantiated supertype supplies the bounds of forwarded stars along the same occurrence path.
        val instantiated = if (arguments.values.any { it is KaStarTypeProjection }) {
            exposed.supertypeWithClassifier(written.classId)
        } else {
            null
        }
        return templatePathExposesMutable(
            written = written,
            template = supertype,
            instantiated = instantiated,
            path = path,
            context = NarrowedContext(arguments = arguments, visited = visited),
        )
    }

    // A path that ends inside the template lands on a fixed argument, which has no dependency on the written one.
    private fun templatePathExposesMutable(
        written: KaType,
        template: KaType,
        instantiated: KaType?,
        path: List<Int>,
        context: NarrowedContext,
    ): Boolean {
        val state = ExposureState(
            written = renderQualified(written),
            target = renderQualified(template),
            path = path,
            isTemplate = true,
        )
        if (state in context.visited) return false
        val nextContext = context.copy(visited = context.visited + state)
        val parameter = (template.unwrap() as? KaTypeParameterType)?.symbol
        return when {
            parameter != null -> {
                val projection = nextContext.arguments[parameter]
                val argument = if (projection is KaStarTypeProjection) instantiated else projection?.type
                argument?.let(::starBounds).orEmpty().any { bound ->
                    exposesMutable(written = written, exposed = bound, path = path, visited = nextContext.visited)
                }
            }

            path.isEmpty() -> {
                false
            }

            else -> {
                written.classTypes().any { source ->
                    template.classTypes().any { target ->
                        alignedTemplateExposesMutable(
                            written = source,
                            template = target,
                            instantiated = instantiated,
                            path = path,
                            context = nextContext,
                        )
                    }
                }
            }
        }
    }

    private fun alignedTemplateExposesMutable(
        written: KaClassType,
        template: KaClassType,
        instantiated: KaType?,
        path: List<Int>,
        context: NarrowedContext,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val suffix = path.drop(1)
        val aligned = template.viewedAs(written.classId)
        return if (aligned == null) {
            // Contravariance can make the written classifier narrower at a nested level.
            val wider = written.supertypeWithClassifier(template.classId)
            wider != null && written.widenedArgumentPaths(template.classId, index).any { prefix ->
                templatePathExposesMutable(
                    written = wider,
                    template = template,
                    instantiated = instantiated,
                    path = prefix + suffix,
                    context = context,
                )
            }
        } else {
            val argument = written.argumentType(index)
            val templateArgument = aligned.argumentType(index)
            val instantiatedArgument = instantiated?.classTypes().orEmpty().firstNotNullOfOrNull { type ->
                type.viewedAs(written.classId)?.argumentType(index)
            }
            argument != null && templateArgument != null &&
                templatePathExposesMutable(
                    written = argument,
                    template = templateArgument,
                    instantiated = instantiatedArgument,
                    path = suffix,
                    context = context,
                )
        }
    }

    // A forwarded star reaches the path as a captured type, whose supertypes are the parameter's substituted bounds.
    // Walk those, since a captured type has no type arguments of its own, while preserving flexible platform types.
    private fun starBounds(type: KaType): List<KaType> = with(session) {
        val captured = type.unwrap() as? KaCapturedType
        if (captured != null) captured.directSupertypes.toList() else listOf(type)
    }

    private fun KaClassType.viewedAs(classifier: ClassId): KaClassType? =
        takeIf { it.classId == classifier } ?: supertypeWithClassifier(classifier)

    private fun KaType.supertypeWithClassifier(classId: ClassId): KaClassType? = with(session) {
        allSupertypes.flatMap { it.classTypes() }.firstOrNull { it.classId == classId }
    }

    private data class ExposureState(
        val written: String,
        val target: String,
        val path: List<Int>,
        val isTemplate: Boolean,
    )

    private data class NarrowedContext(
        val arguments: Map<KaTypeParameterSymbol, KaTypeProjection>,
        val visited: Set<ExposureState>,
    )

    // An active call counts as unreported to break a cycle for the current walk. Its callers can observe that
    // provisional answer, so none of those active queries can settle a cached result.
    private class CallTypeCache {
        @Suppress("AvoidMutableCollections")
        private val settled = IdentityHashMap<KtCallExpression, KaType?>()

        @Suppress("AvoidMutableCollections")
        private val active = IdentityHashMap<KtCallExpression, Boolean>()

        fun resolve(expression: KtCallExpression, evaluate: KtCallExpression.() -> KaType?): KaType? {
            if (settled.containsKey(expression)) return settled[expression]
            return if (active.containsKey(expression)) {
                active.replaceAll { _, _ -> true }
                null
            } else {
                active[expression] = false
                try {
                    val type = expression.evaluate()
                    if (active[expression] == false) settled[expression] = type
                    type
                } finally {
                    active.remove(expression)
                }
            }
        }
    }
}

private fun isInPrivateOrLocalScope(element: PsiElement): Boolean {
    val isInScopeBody = element.parents.filterIsInstance<KtDeclaration>()
        .any { it.scopeBody()?.isAncestor(element, strict = false) == true }
    val exposedConstructorProperty = element.parents.filterIsInstance<KtParameter>()
        .firstOrNull {
            it.hasValOrVar() && !it.isPrivate() && it.typeReference?.isAncestor(element, strict = false) == true
        }
        ?.ownerFunction as? KtPrimaryConstructor
    val isInPrivateDeclaration = element.parents.filterIsInstance<KtNamedDeclaration>()
        .any { it.isPrivate() && it != exposedConstructorProperty }
    return isInScopeBody || isInPrivateDeclaration
}

// A named declaration outside every private declaration, local scope, and local class exposes its inferred type.
private fun isExposed(declaration: KtNamedDeclaration): Boolean =
    declaration.name != null && !declaration.isPrivate() && !isInPrivateOrLocalScope(declaration) &&
        declaration.parents.filterIsInstance<KtClassOrObject>().none { it.isLocal }

// Destructured lambda and loop parameters only read elements, like plain lambda and loop parameters.
private val KtDestructuringDeclarationEntry.isInParameter: Boolean
    get() = (parent as? KtDestructuringDeclaration)?.parent is KtParameter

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

private tailrec fun KaType.unwrap(): KaType = when (this) {
    is KaFlexibleType -> lowerBound.unwrap()
    is KaDefinitelyNotNullType -> original.unwrap()
    else -> this
}

// The class types an exposed type is made of.
private fun KaType.classTypes(): List<KaClassType> = when (val type = unwrap()) {
    is KaClassType -> listOf(type)
    is KaIntersectionType -> type.conjuncts.flatMap { it.classTypes() }
    else -> emptyList()
}

private fun KaType.pathsTo(parameter: KaTypeParameterSymbol): List<List<Int>> {
    val type = unwrap()
    return if (type is KaTypeParameterType) {
        if (type.symbol == parameter) listOf(emptyList()) else emptyList()
    } else {
        type.classTypes().flatMap { classifier ->
            classifier.allTypeArguments.flatMapIndexed { index, argument ->
                argument.type?.pathsTo(parameter).orEmpty().map { listOf(index) + it }
            }
        }
    }
}

private val KaClassType.allTypeArguments: List<KaTypeProjection>
    get() = if (this is KaFunctionType) typeArguments else qualifiers.asReversed().flatMap { it.typeArguments }

private fun KaClassType.argumentType(index: Int): KaType? = allTypeArguments.getOrNull(index)?.type

private fun KtTypeReference.argumentIndex(argument: KtTypeReference): Int = argumentTypeReferences().indexOf(argument)

// Match `KaClassType.typeArguments` (inner-to-outer qualifiers) and `KaFunctionType.typeArguments` (context
// parameters before receiver, value parameters, and return type).
private fun KtTypeReference.argumentTypeReferences(): List<KtTypeReference?> =
    when (val inner = typeElement.unwrapNullable()) {
        is KtUserType -> generateSequence(inner) { it.qualifier }.flatMap { it.typeArgumentsAsTypes }.toList()
        is KtFunctionType -> contextParameterList().contextTypeReferences() + inner.typeArgumentsAsTypes
        else -> inner?.typeArgumentsAsTypes.orEmpty()
    }

private tailrec fun KtTypeElement?.unwrapNullable(): KtTypeElement? =
    if (this is KtNullableType) innerType.unwrapNullable() else this

private fun KtTypeReference.contextParameterList(): KtContextParameterList? =
    modifierList?.contextParameterList ?: (typeElement as? KtNullableType)?.modifierList?.contextParameterList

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

// A type parameter of a mutable class, such as MutableEntry.value's V, is not itself a mutable classifier.
private val KaType.hasMutableCollectionClassifier: Boolean
    get() {
        val classId = (this as? KaClassType)?.classId ?: return false
        val fqName = classId.asSingleFqName().asString()
        return fqName.startsWith("kotlin.collections.") && "Mutable" in fqName
    }

private val BUILDER_FUNCTION_FQ_NAMES = setOf(
    "kotlin.collections.buildList",
    "kotlin.collections.buildSet",
    "kotlin.collections.buildMap",
    "kotlinx.collections.immutable.mutate",
)
