@file:OptIn(KaExperimentalApi::class)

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
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaCapturedType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaStarTypeProjection
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.api.types.KaTypeProjection
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeReference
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
@Suppress("TooManyFunctions")
internal class MutableCollectionAnalysis(
    private val session: KaSession,
    private val isPrivateAndLocalAllowed: Boolean,
) {
    private val flow = CollectionValueFlow(session)

    private val callTypes = CallTypeCache { expression ->
        reportableCollectionType(expression)?.takeUnless { isCoveredBySource(expression) }
    }

    @Suppress("AvoidMutableCollections")
    private val annotationTypes = IdentityHashMap<KtTypeReference, KaType?>()

    fun reportableCallType(expression: KtCallExpression): String? = callTypes.resolve(expression)?.let(::render)

    fun reportableInferredType(value: KtExpression, declaration: KtNamedDeclaration): String? =
        inferredMutableType(value, declaration)?.let(::render)

    fun reportableType(reference: KtTypeReference): String? = typeOf(reference)?.let(::render)

    fun reportableComponentType(entry: KtDestructuringDeclarationEntry): String? {
        val isImplicitEntry = entry.typeReference == null && entry.nameIdentifier?.text != "_" && !entry.isInParameter
        if (!isImplicitEntry || isCollectionUseAllowed(entry)) return null
        return componentType(entry)?.let(::render)
    }

    // The expression a property's value comes from: its initializer, a `by lazy { ... }` delegate, or its getter's
    // body.
    fun valueExpression(property: KtProperty): KtExpression? =
        property.initializer ?: session.standardLazyDelegate(property) ?: property.getter?.bodyExpression

    private fun render(type: KaType): String = with(session) {
        type.render(KaTypeRendererForSource.WITH_SHORT_NAMES, Variance.INVARIANT)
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
        val enclosing = reference.takeIf { it.isNestedInFunctionValueContext }
            ?.getStrictParentOfType<KtTypeReference>() ?: return reference.type
        val annotation = reference.getStrictParentOfType<KtAnnotationEntry>()
        if (annotation?.typeReference == reference) {
            annotationType(annotation, reference)
        } else {
            val type = resolvedType(enclosing)?.lowerBoundIfFlexible()
            val written = type?.abbreviation ?: (type as? KaClassType)
            written?.argumentType(enclosing.argumentIndex(reference))
        }
    }

    // Resolve the annotation in the original lexical context, where imports and enclosing type parameters apply.
    // Its type arguments are metadata and have no exposed position in allowPrivateAndLocal mode.
    private fun annotationType(annotation: KtAnnotationEntry, reference: KtTypeReference): KaType? = when {
        isPrivateAndLocalAllowed || annotation.typeArguments.isEmpty() -> null

        annotationTypes.containsKey(reference) -> annotationTypes[reference]

        else -> {
            val fragment = KtPsiFactory(reference.project).createTypeCodeFragment(reference.text, reference)
            fragment.getContentElement()?.let { content ->
                val pointer = analyzeWithSession(fragment) { content.type.createPointer() }
                with(session) { pointer.restore() }
            }.also { annotationTypes[reference] = it }
        }
    }

    private fun componentType(entry: KtDestructuringDeclarationEntry): KaType? =
        with(session) { entry.returnType }.takeIf { isMutableCollection(it) }

    private fun inferredMutableType(value: KtExpression, declaration: KtNamedDeclaration): KaType? {
        val type = inferredDeclarationType(value)?.takeIf { isMutableCollection(it) } ?: return null
        val isAllowedScope = isPrivateAndLocalAllowed && !isExposed(declaration) && isInPrivateOrLocalScope(value)
        return type.takeUnless { isAllowedScope || isInsideCollectionBuilder(value) }
    }

    private fun isCollectionUseAllowed(element: KtElement): Boolean =
        isInsideCollectionBuilder(element) || (isPrivateAndLocalAllowed && isInPrivateOrLocalScope(element))

    private fun reportableCollectionType(expression: KtCallExpression): KaType? {
        val type = with(session) { expression.expressionType }
            ?.takeIf { isMutableCollection(it) && !isCollectionUseAllowed(expression) }
            ?: return null
        val isCoveredByResult = generateSequence<KtExpression>(expression, flow::enclosingResult).any { result ->
            inferredDeclarationType(result)?.let(::isMutableCollection) == true ||
                declaredResultType(result)?.let { covers(it, type) } == true
        }
        return type.takeUnless { isCoveredByResult }
    }

    // A call that shares its receiver or returns a lambda's result is covered when one of those values is reported.
    private fun isCoveredBySource(expression: KtCallExpression): Boolean {
        val receiver = expression.getQualifiedExpressionForSelector()
            ?.takeIf { flow.sharesReceiver(expression) }
            ?.receiverExpression
        val sources = listOfNotNull(receiver) + flow.valueParts(expression)
        return flow.sharedImplicitReceiver(expression) != null ||
            sources.asSequence().flatMap(flow::valueSources).any(::isReportedSource)
    }

    // A value already reported where it was made, declared, or cast, so a call returning it is not reported again.
    private fun isReportedSource(expression: KtExpression): Boolean = when (expression) {
        is KtCallExpression -> reportableCollectionType(expression) != null

        is KtBinaryExpressionWithTypeRHS -> !isCollectionUseAllowed(expression) &&
            expression.right?.let { with(session) { it.type } }?.let(::isMutableCollection) == true

        is KtThisExpression -> !isCollectionUseAllowed(expression)

        is KtNameReferenceExpression -> !isCollectionUseAllowed(expression) && isCoveredValue(expression)

        else -> false
    }

    // A variable declared with a mutable type that was itself reported. Smart casts and generic reads are not
    // followed, so such a use is reported again.
    private fun isCoveredValue(reference: KtNameReferenceExpression): Boolean {
        val variable = with(session) { reference.resolveToCall()?.successfulVariableAccessCall()?.symbol }
            ?: return false
        return isMutableCollection(variable.returnType) && hasReportableDeclaration(variable)
    }

    // Inspect the declaration rather than the type at the use site, which may be smart-cast or substituted.
    private fun hasReportableDeclaration(variable: KaVariableSymbol): Boolean = when (val declaration = variable.psi) {
        is KtProperty -> {
            val explicitType = declaration.declaredTypeReference
            val value = valueExpression(declaration)
            when {
                explicitType != null -> typeOf(explicitType) != null
                value != null -> inferredMutableType(value, declaration) != null
                else -> false
            }
        }

        is KtParameter -> {
            declaration.typeReference?.let { typeOf(it) != null } != false
        }

        is KtDestructuringDeclarationEntry -> {
            declaration.typeReference?.let { typeOf(it) != null }
                ?: (componentType(declaration) != null || declaration.isInParameter)
        }

        // Inferred lambda parameters and other implicit bindings still represent an existing collection.
        else -> {
            variable !is KaPropertySymbol
        }
    }

    private fun inferredDeclarationType(value: KtExpression): KaType? = with(session) {
        when (val declaration = value.parent) {
            is KtProperty -> declaration.takeIf { it.declaredTypeReference == null }?.symbol?.returnType

            is KtNamedFunction -> declaration.takeIf { it.typeReference == null && !it.hasBlockBody() }
                ?.symbol
                ?.returnType

            is KtPropertyAccessor -> declaration.takeIf { it.isInferredExpressionGetter() }
                ?.property
                ?.symbol
                ?.returnType

            is KtPropertyDelegate -> lazyProperty(value)?.takeIf { it.declaredTypeReference == null }
                ?.symbol
                ?.returnType

            else -> null
        }
    }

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
        val declared = reference.type
        isMutableCollection(declared) && type.isSubtypeOf(declared)
    }

    private fun isInsideCollectionBuilder(element: KtElement): Boolean = element.parents
        .filterIsInstance<KtCallExpression>()
        .any { call -> session.resolvedFunction(call)?.fqNameString in BUILDER_FUNCTION_FQ_NAMES }

    // Flexible (platform) types from Java interop are only possibly mutable, so they don't count.
    private fun isMutableCollection(type: KaType): Boolean = when (type) {
        is KaFlexibleType -> false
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
        val slot = exposedFunctionType(function.valueExpression)?.let { signatureSlots(function, it) }
            ?.firstOrNull { (root, _) -> root.isAncestor(reference, strict = false) }
        return slot?.let { (root, exposed) -> exposesTypeReference(root, exposed, reference) } != true
    }

    private fun exposesTypeReference(root: KtTypeReference, exposed: KaType, reference: KtTypeReference): Boolean {
        val path = reference.pathFrom(root) ?: return false
        // A function value's vararg input has the written element type in its callable signature.
        return writtenType(root)?.let { written ->
            expandedPaths(written, path).any { exposesMutable(written, exposed, it) }
        } == true
    }

    private fun isInPrivateOrLocalScope(element: PsiElement): Boolean =
        element.parents.filterIsInstance<KtDeclaration>()
            .any { it.scopeBody()?.isAncestor(element, strict = false) == true } ||
            element.parents.filterIsInstance<KtNamedDeclaration>().any { it.isPrivate() }

    // A named declaration outside every private declaration, local scope, and local class exposes its inferred type.
    private fun isExposed(declaration: KtNamedDeclaration): Boolean =
        declaration.name != null && !declaration.isPrivate() && !isInPrivateOrLocalScope(declaration) &&
            declaration.parents.filterIsInstance<KtClassOrObject>().none { it.isLocal }

    private fun exposedFunctionType(value: KtExpression): KaFunctionType? {
        val result = generateSequence(value, flow::enclosingResult).lastOrNull() ?: value
        val outerFunction = returningFunctionValue(result)
        if (outerFunction != null) {
            return exposedFunctionType(outerFunction.valueExpression)?.returnType.asFunctionType()
        }
        val declaration = when (val parent = result.parent) {
            is KtPropertyAccessor -> parent.takeIf { it.isInferredExpressionGetter() }?.property
            is KtNamedDeclaration -> parent
            else -> null
        }
        return inferredDeclarationType(result).asFunctionType()?.takeIf { declaration?.let(::isExposed) == true }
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
    private fun signatureSlots(function: KtFunction, exposed: KaFunctionType): List<Pair<KtTypeReference, KaType>> =
        with(session) {
            val symbol = function.symbol as? KaFunctionSymbol ?: return emptyList()
            val contexts = symbol.contextParameters.indices.map { index ->
                function.contextParameters.getOrNull(index)?.typeReference
            }
            val receiver = listOfNotNull(symbol.receiverParameter).map { function.receiverTypeReference }
            val roots = contexts + receiver + function.valueParameters.map { it.typeReference }
            val inputs = exposed.contextParameterTypes + listOfNotNull(exposed.receiverType) + exposed.parameterTypes
            val inputSlots = if (roots.size == inputs.size) roots.zip(inputs) else emptyList()
            (inputSlots + (function.typeReference to exposed.returnType)).mapNotNull { (root, type) ->
                root?.let { it to type }
            }
        }

    // Convert a path through written type arguments to paths through the expanded semantic type. An alias's
    // parameter can occur at several positions in its expansion or can disappear entirely.
    private fun expandedPaths(type: KaType, path: List<Int>): List<List<Int>> = with(session) {
        val index = path.firstOrNull() ?: return listOf(emptyList())
        val expanded = type.lowerBoundIfFlexible()
        val written = expanded.abbreviation ?: (expanded as? KaClassType)
        val argument = written?.argumentType(index) ?: return emptyList()
        val alias = written.symbol as? KaTypeAliasSymbol
        val prefixes = if (alias == null) {
            listOf(listOf(index))
        } else {
            alias.typeParameters.getOrNull(index)?.let { alias.expandedType.pathsTo(it) }.orEmpty()
        }
        val suffixes = expandedPaths(argument, path.drop(1))
        prefixes.flatMap { prefix -> suffixes.map { prefix + it } }
    }

    private fun exposesMutable(written: KaType, exposed: KaType, path: List<Int>): Boolean {
        val index = path.firstOrNull()
        if (index == null) return isMutableCollection(exposed)
        val suffix = path.drop(1)
        return written.classTypes().any { source ->
            exposed.classTypes().any { target -> alignedPathExposesMutable(source, target, index, suffix) }
        }
    }

    private fun alignedPathExposesMutable(
        written: KaClassType,
        exposed: KaClassType,
        index: Int,
        suffix: List<Int>,
    ): Boolean {
        if (written.classId == exposed.classId) {
            val argument = written.argumentType(index)
            val exposedArgument = exposed.argumentType(index)
            return argument != null && exposedArgument != null && exposesMutable(argument, exposedArgument, suffix)
        }
        val wider = written.supertypeWithClassifier(exposed.classId)
        return if (wider == null) {
            // A callback input can narrow. Follow the written argument through the exposed class's declaration.
            narrowedPathExposesMutable(written, exposed, listOf(index) + suffix)
        } else {
            written.widenedArgumentPaths(exposed.classId, index).any { prefix ->
                exposesMutable(wider, exposed, prefix + suffix)
            }
        }
    }

    // Project the occurrence before substituting actual types. A fixed supertype argument has no dependency on
    // the written argument, even if the two types are equal.
    private fun KaClassType.widenedArgumentPaths(superclass: ClassId, index: Int): List<List<Int>> = with(session) {
        val template = symbol.defaultType as? KaClassType ?: return emptyList()
        val parameter = template.argumentType(index) as? KaTypeParameterType
        parameter?.let { template.supertypeWithClassifier(superclass)?.pathsTo(it.symbol) }.orEmpty()
    }

    // Check the exposed declaration's generic supertype for dependencies on its own and enclosing type parameters.
    private fun narrowedPathExposesMutable(written: KaClassType, exposed: KaClassType, path: List<Int>): Boolean =
        with(session) {
            val template = exposed.symbol.defaultType as? KaClassType ?: return false
            val supertype = template.supertypeWithClassifier(written.classId) ?: return false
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
            templatePathExposesMutable(written, supertype, instantiated, path, arguments)
        }

    // A path that ends inside the template lands on a fixed argument, which has no dependency on the written one.
    private fun templatePathExposesMutable(
        written: KaType,
        template: KaType,
        instantiated: KaType?,
        path: List<Int>,
        arguments: Map<KaTypeParameterSymbol, KaTypeProjection>,
    ): Boolean {
        val parameter = (template.unwrap() as? KaTypeParameterType)?.symbol
        return when {
            parameter != null -> {
                val projection = arguments[parameter]
                val argument = if (projection is KaStarTypeProjection) instantiated else projection?.type
                argument?.starBounds().orEmpty().any { exposesMutable(written, it, path) }
            }

            path.isEmpty() -> false

            else -> written.classTypes().any { source ->
                template.classTypes().any { target ->
                    alignedTemplatePathExposesMutable(source, target, instantiated, path, arguments)
                }
            }
        }
    }

    private fun alignedTemplatePathExposesMutable(
        written: KaClassType,
        template: KaClassType,
        instantiated: KaType?,
        path: List<Int>,
        arguments: Map<KaTypeParameterSymbol, KaTypeProjection>,
    ): Boolean {
        val index = path.firstOrNull() ?: return false
        val suffix = path.drop(1)
        val aligned = template.viewedAs(written.classId)
        return if (aligned == null) {
            // Contravariance can make the written classifier narrower at a nested level.
            val wider = written.supertypeWithClassifier(template.classId)
            wider != null && written.widenedArgumentPaths(template.classId, index).any { prefix ->
                templatePathExposesMutable(wider, template, instantiated, prefix + suffix, arguments)
            }
        } else {
            val argument = written.argumentType(index)
            val templateArgument = aligned.argumentType(index)
            val instantiatedArgument = instantiated?.classTypes()?.firstNotNullOfOrNull { type ->
                type.viewedAs(written.classId)?.argumentType(index)
            }
            argument != null && templateArgument != null &&
                templatePathExposesMutable(argument, templateArgument, instantiatedArgument, suffix, arguments)
        }
    }

    // A forwarded star reaches the path as a captured type, whose supertypes are the parameter's substituted bounds.
    // Walk those, since a captured type has no type arguments of its own.
    private fun KaType.starBounds(): List<KaType> = with(session) {
        val type = unwrap()
        if (type is KaCapturedType) type.directSupertypes.toList() else listOf(type)
    }

    private fun KaClassType.viewedAs(classifier: ClassId): KaClassType? =
        takeIf { it.classId == classifier } ?: supertypeWithClassifier(classifier)

    private fun KaType.supertypeWithClassifier(classId: ClassId): KaClassType? = with(session) {
        allSupertypes.flatMap { it.classTypes() }.firstOrNull { it.classId == classId }
    }
}

// An active call counts as unreported to break a cycle for the current walk. Its callers can observe that
// provisional answer, so none of those active queries can settle a cached result.
private class CallTypeCache(private val evaluate: (KtCallExpression) -> KaType?) {
    @Suppress("AvoidMutableCollections")
    private val settled = IdentityHashMap<KtCallExpression, KaType?>()

    @Suppress("AvoidMutableCollections")
    private val active = IdentityHashMap<KtCallExpression, Boolean>()

    fun resolve(expression: KtCallExpression): KaType? {
        if (settled.containsKey(expression)) return settled[expression]
        return if (active.containsKey(expression)) {
            active.replaceAll { _, _ -> true }
            null
        } else {
            active[expression] = false
            try {
                val type = evaluate(expression)
                if (active[expression] == false) settled[expression] = type
                type
            } finally {
                active.remove(expression)
            }
        }
    }
}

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

private val KtFunction.valueExpression: KtExpression
    get() = (this as? KtFunctionLiteral)?.parent as? KtLambdaExpression ?: this

// A lambda or anonymous function, which is a value rather than a declaration of its own.
private val KtDeclaration.isFunctionValue: Boolean
    get() = this is KtFunctionLiteral || (this is KtNamedFunction && name == null)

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

private fun KaType.pathsTo(parameter: KaTypeParameterSymbol): List<List<Int>> = when (val type = unwrap()) {
    is KaTypeParameterType -> if (type.symbol == parameter) listOf(emptyList()) else emptyList()

    else -> type.classTypes().flatMap { classifier ->
        classifier.typeArguments.flatMapIndexed { index, argument ->
            argument.type?.pathsTo(parameter).orEmpty().map { listOf(index) + it }
        }
    }
}

private fun KaClassType.argumentType(index: Int): KaType? = typeArguments.getOrNull(index)?.type

private fun KtTypeReference.argumentIndex(argument: KtTypeReference): Int =
    typeElement?.typeArgumentsAsTypes.orEmpty().indexOf(argument)

// The caller selects an ancestor signature root. A reference outside every type argument has no path to it.
private fun KtTypeReference.pathFrom(root: KtTypeReference): List<Int>? {
    val descendants = generateSequence(this) { it.getStrictParentOfType<KtTypeReference>() }.takeWhile { it != root }
    return (descendants + root).zipWithNext { argument, parent -> parent.argumentIndex(argument) }
        .toList().asReversed().takeIf { path -> path.all { it >= 0 } }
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
    get() = (this as? KaClassType)?.classId?.asSingleFqName()?.asString()
        ?.let { it.startsWith("kotlin.collections.") && "Mutable" in it } == true

private val BUILDER_FUNCTION_FQ_NAMES = setOf(
    "kotlin.collections.buildList",
    "kotlin.collections.buildSet",
    "kotlin.collections.buildMap",
    "kotlinx.collections.immutable.mutate",
)
