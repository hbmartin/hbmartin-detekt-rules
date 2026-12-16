@file:OptIn(KaExperimentalApi::class)

package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaBackingFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaVariableSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.analysis.api.types.KaIntersectionType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.lexer.KtTokens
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
        ?.takeUnless { isPrivateAndLocalAllowed && isTypeUseAllowed(reference, it) }

    // FIR resolves the outer vararg annotation to an array. The parameter symbol exposes its written element type.
    // Only a function's or constructor's parameter can be a vararg, and a function type's parameter has no symbol.
    private fun writtenType(reference: KtTypeReference): KaType? = with(session) {
        val parameter = (reference.parent as? KtParameter)?.takeIf {
            it.typeReference == reference && it.ownerFunction != null && it.hasModifier(KtTokens.VARARG_KEYWORD)
        }
        (parameter?.symbol as? KaValueParameterSymbol)?.returnType ?: resolvedType(reference)
    }

    // FIR keeps no element for a type nested in an anonymous function's context parameter, so the Analysis API
    // throws on it. Such a type is read from its enclosing type at the same position.
    private fun resolvedType(reference: KtTypeReference): KaType? = with(session) {
        val enclosing = reference.takeIf { it.isNestedInFunctionValueContext }
            ?.getStrictParentOfType<KtTypeReference>()
        if (enclosing == null) {
            reference.type
        } else {
            val index = enclosing.typeElement?.typeArgumentsAsTypes.orEmpty().indexOf(reference)
            (resolvedType(enclosing)?.lowerBoundIfFlexible() as? KaClassType)?.typeArguments?.getOrNull(index)?.type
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
    private fun isTypeUseAllowed(reference: KtTypeReference, type: KaType): Boolean {
        val function = reference.getStrictParentOfType<KtFunction>()
            ?.takeIf { it.isFunctionValue && it.bodyExpression?.isAncestor(reference, strict = false) != true }
            ?: return isInPrivateOrLocalScope(reference)
        val slot = exposedFunctionType(function.valueExpression)?.let(function::signatureSlots)
            ?.firstOrNull { (root, _) -> root.isAncestor(reference, strict = false) }
        return slot?.let { (root, exposed) -> resolvedType(root)?.let { exposesMutable(it, exposed, type) } } != true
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

    // Whether `exposed` is a mutable collection at a position where `written` has `target`. Inference may have
    // widened a written type, e.g. a `MutableList` and a `MutableSet` branch to `MutableCollection`.
    private fun exposesMutable(written: KaType, exposed: KaType, target: KaType): Boolean = with(session) {
        val isTarget = written.withNullability(false).semanticallyEquals(target.withNullability(false))
        (isTarget && isMutableCollection(exposed)) ||
            alignedArguments(written, exposed).any { (argument, exposedArgument) ->
                exposesMutable(argument, exposedArgument, target)
            }
    }

    // Pairs each type argument of the exposed type with the written argument at that position, read through the
    // written type's supertype with the exposed classifier. Star projections have no type and are skipped.
    private fun alignedArguments(written: KaType, exposed: KaType): List<Pair<KaType, KaType>> = with(session) {
        exposed.classTypes().flatMap { exposedClass ->
            val aligned = (sequenceOf(written) + written.allSupertypes)
                .mapNotNull { it.lowerBoundIfFlexible() as? KaClassType }
                .firstOrNull { it.classId == exposedClass.classId }
            aligned?.typeArguments.orEmpty().zip(exposedClass.typeArguments).mapNotNull { (argument, exposedArgument) ->
                argument.type?.let { type -> exposedArgument.type?.let { type to it } }
            }
        }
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

// The class types an exposed type is made of.
private fun KaType.classTypes(): List<KaClassType> = when (this) {
    is KaClassType -> listOf(this)
    is KaFlexibleType -> lowerBound.classTypes()
    is KaDefinitelyNotNullType -> original.classTypes()
    is KaIntersectionType -> conjuncts.flatMap { it.classTypes() }
    else -> emptyList()
}

// Each type written in a function value's signature, with the type at the same position in its exposed type.
private fun KtFunction.signatureSlots(type: KaFunctionType): List<Pair<KtTypeReference, KaType>> {
    val slots = contextParameters.map { it.typeReference }.zip(type.contextParameterTypes) +
        listOf(receiverTypeReference to type.receiverType) +
        valueParameters.map { it.typeReference }.zip(type.parameterTypes) +
        listOf(typeReference to type.returnType)
    return slots.mapNotNull { (root, exposed) -> root?.let { written -> exposed?.let { written to it } } }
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
