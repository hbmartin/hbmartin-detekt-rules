package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.isBuiltinFunctionalType
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext

// Private declarations and the bodies of functions, lambdas, accessors, and `init` blocks are local scope.
// A lambda returned by an inferred function-typed expression body exposes its signature when the declaration does.
internal fun PsiElement.isInPrivateOrLocalScope(flow: MutableValueFlow): Boolean {
    val scope = parents.filterIsInstance<KtDeclaration>()
        .firstOrNull { it.scopeBody()?.isAncestor(this, strict = false) == true }
    val isLocal = scope != null &&
        (!isInExposedSignature(scope, flow) || scope.isInPrivateOrLocalScope(flow))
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

// In the signature of a lambda or anonymous function that this untyped expression body can return.
private fun PsiElement.isInExposedSignature(scope: KtDeclaration, flow: MutableValueFlow): Boolean {
    val function = getStrictParentOfType<KtFunction>()?.takeIf { it is KtFunctionLiteral || it.name == null }
    val value = (function as? KtFunctionLiteral)?.parent ?: function
    val body = (scope as? KtDeclarationWithBody)?.takeIf { it.hasInferredFunctionType(flow.bindingContext) }
        ?.bodyExpression
    return body != null && value != null && body.valueSources(flow).any { it == value }
}

private fun KtDeclarationWithBody.hasInferredFunctionType(bindingContext: BindingContext): Boolean {
    val type = when (this) {
        is KtNamedFunction -> {
            takeIf { it.typeReference == null }?.let { bindingContext[BindingContext.FUNCTION, it]?.returnType }
        }
        is KtPropertyAccessor -> {
            takeIf { it.isGetter && it.returnTypeReference == null && it.property.typeReference == null }
                ?.let { bindingContext[BindingContext.VARIABLE, it.property]?.type }
        }
        else -> {
            null
        }
    }
    return !hasBlockBody() && type?.isBuiltinFunctionalType == true
}
