package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.types.KotlinType

// A function value's signature takes the scope of the declaration that exposes it.
internal fun PsiElement.isInPrivateOrLocalScope(flow: MutableValueFlow): Boolean {
    val reference = this as? KtTypeReference
    val function = reference?.getStrictParentOfType<KtFunction>()
        ?.takeIf { it.isFunctionValue && it.bodyExpression?.isAncestor(this, strict = false) != true }
    val exposing = function?.exposingDeclaration(reference, flow)
    val isLocal = exposing?.isInPrivateOrLocalScope(flow) ?: if (function != null) {
        true
    } else {
        parents.filterIsInstance<KtDeclaration>().any { it.scopeBody()?.isAncestor(this, strict = false) == true }
    }
    return isLocal || parents.filterIsInstance<KtNamedDeclaration>().any { it.isPrivate() }
}

// A named declaration outside every private declaration, local scope, and local class exposes its inferred type.
internal fun KtNamedDeclaration.isExposed(flow: MutableValueFlow): Boolean =
    name != null && !isPrivate() && !isInPrivateOrLocalScope(flow) &&
        parents.filterIsInstance<KtClassOrObject>().none { it.isLocal }

private fun KtDeclaration.scopeBody(): PsiElement? = when (this) {
    is KtDeclarationWithBody -> bodyExpression
    is KtAnonymousInitializer -> body
    else -> null
}

// The declaration whose inferred type includes the lambda or anonymous function in whose signature this is.
private fun KtFunction.exposingDeclaration(reference: KtTypeReference, flow: MutableValueFlow): KtDeclaration? {
    val nearest = parents.filterIsInstance<KtDeclaration>().firstOrNull { !it.isFunctionValue }
    // A local binding can name the callback before a scope block stores it on a receiver that escapes. The block can
    // contain the binding, or come after it and store a reference to it.
    val local = (nearest as? KtProperty)?.takeIf { it.isLocal }
    val variable = local?.let { flow.bindingContext[BindingContext.VARIABLE, it]?.original }
    val references = local?.parent?.collectDescendantsOfType<KtNameReferenceExpression> { use ->
        variable != null && use.referencedVariable(flow.bindingContext)?.original == variable
    }.orEmpty()
    val starts = listOfNotNull(local?.let { it to valueExpression }) + references.map { it to it }
    val receiverResults = starts.asSequence().flatMap { (start, value) ->
        start.parents.takeWhile { it !is KtNamedFunction && it !is KtPropertyAccessor }
            .filterIsInstance<KtCallExpression>()
            .mapNotNull { call ->
                val declaration = call.parents.filterIsInstance<KtDeclaration>().firstOrNull { !it.isFunctionValue }
                val resultOwner = (declaration as? KtPropertyAccessor)?.property ?: declaration
                declaration?.takeIf {
                    (resultOwner as? KtNamedDeclaration)?.isExposed(flow) == true &&
                        call.receiverBlockStoresCallback(value, flow) == true
                }?.let { it to value }
            }
    }.distinct()
    val ownResult = listOfNotNull(nearest?.let { it to valueExpression })
    return (receiverResults + ownResult).firstOrNull { (declaration, carrier) ->
        declaration.exposesCallback(function = this, reference = reference, flow = flow, carrier = carrier)
    }?.first
}

// The walk from this declaration's result looks for the carrier, the function value or a reference that holds it.
private fun KtDeclaration.exposesCallback(
    function: KtFunction,
    reference: KtTypeReference,
    flow: MutableValueFlow,
    carrier: KtExpression,
): Boolean {
    val result = when (this) {
        is KtProperty -> valueExpression(flow.bindingContext)
        is KtDeclarationWithBody -> bodyExpression
        else -> null
    }
    val type = inferredType(flow.bindingContext)
    return type != null && result.exposesSignature(
        function = function,
        reference = reference,
        exposedType = type,
        flow = flow,
        carrier = carrier,
    )
}

internal val KtFunction.valueExpression: KtExpression
    get() = (this as? KtFunctionLiteral)?.parent as? KtLambdaExpression ?: this

// A lambda or anonymous function, which is a value rather than a declaration of its own.
private val KtDeclaration.isFunctionValue: Boolean
    get() = this is KtFunctionLiteral || this is KtNamedFunction && name == null

// The type a declaration infers from its value: an untyped expression body, initializer, delegate, or getter.
private fun KtDeclaration.inferredType(bindingContext: BindingContext): KotlinType? = when (this) {
    is KtNamedFunction -> {
        takeIf { it.typeReference == null && !it.hasBlockBody() }
            ?.let { bindingContext[BindingContext.FUNCTION, it]?.returnType }
    }
    is KtProperty -> {
        takeIf { it.declaredTypeReference == null }?.let { bindingContext[BindingContext.VARIABLE, it]?.type }
    }
    is KtPropertyAccessor -> {
        takeIf { it.isGetter && !it.hasBlockBody() && it.property.declaredTypeReference == null }
            ?.let { bindingContext[BindingContext.VARIABLE, it.property]?.type }
    }
    else -> {
        null
    }
}
