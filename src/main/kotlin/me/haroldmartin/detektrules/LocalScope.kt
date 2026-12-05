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
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtTypeReference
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
    val declarations = parents.filterIsInstance<KtDeclaration>().filterNot { it.isFunctionValue }
    return declarations.firstOrNull { it.exposesStoredCallback(this, reference, flow) }
        ?: declarations.firstOrNull()?.takeIf { declaration ->
            val type = declaration.inferredType(flow.bindingContext)
            type != null && declaration.resultValue(flow.bindingContext).exposesSignature(
                function = this,
                reference = reference,
                exposedType = type,
                flow = flow,
            )
        }
}

// Look for calls in the exposed result, then check the references that actually carry this callback into their blocks.
private fun KtDeclaration.exposesStoredCallback(
    function: KtFunction,
    reference: KtTypeReference,
    flow: MutableValueFlow,
): Boolean {
    val context = flow.bindingContext
    val resultOwner = (this as? KtPropertyAccessor)?.property ?: this
    val type = inferredType(context)?.takeIf { (resultOwner as? KtNamedDeclaration)?.isExposed(flow) == true }
    val calls = type?.let { flow.callbackReferences(containingKtFile).receiverResults(this, it) }.orEmpty()
    if (calls.isEmpty()) return false

    val value = function.valueExpression
    val source = value.parents.filterIsInstance<KtExpression>().firstOrNull {
        it.localBinding(context) != null && it.boundValue()?.isAncestor(value, strict = false) == true
    }
    val variable = source?.localBinding(context)
    val isSource = source != null && variable != null && source.boundValue().exposesSignature(
        function = function,
        reference = reference,
        exposedType = variable.type,
        flow = flow,
    )
    val reads = if (isSource) {
        flow.callbackReferences(value.containingKtFile).carriers(source, variable)
    } else {
        emptySet()
    }
    return (sequenceOf(value) + reads.asSequence()).any { carrier ->
        carrier.parents.filterIsInstance<KtCallExpression>().any { call ->
            calls[call].orEmpty().any { expected ->
                call.exposesSignature(
                    function = function,
                    reference = reference,
                    exposedType = expected,
                    flow = flow,
                    carrier = carrier,
                )
            }
        }
    }
}

internal fun KtDeclaration.resultValue(context: BindingContext): KtExpression? = when (this) {
    is KtProperty -> valueExpression(context)
    is KtDeclarationWithBody -> bodyExpression
    else -> null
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
