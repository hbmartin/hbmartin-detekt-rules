package me.haroldmartin.detektrules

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
// An untyped expression body is also its declaration's inferred result, so a lambda or anonymous function it
// can return exposes its signature: that is local only if the declaration itself is.
internal fun PsiElement.isInPrivateOrLocalScope(bindingContext: BindingContext): Boolean {
    val scope = parents.filterIsInstance<KtDeclaration>()
        .firstOrNull { it.scopeBody()?.isAncestor(this, strict = false) == true }
    val isLocal = scope != null &&
        (!isInExposedSignature(scope, bindingContext) || scope.isInPrivateOrLocalScope(bindingContext))
    return isLocal || parents.filterIsInstance<KtNamedDeclaration>().any { it.isPrivate() }
}

// A named declaration outside every private declaration, local scope, and local class exposes its inferred type.
internal fun KtNamedDeclaration.isExposed(bindingContext: BindingContext): Boolean =
    name != null && !isPrivate() && !isInPrivateOrLocalScope(bindingContext) &&
        parents.filterIsInstance<KtClassOrObject>().none { it.isLocal }

private fun KtDeclaration.scopeBody(): PsiElement? = when (this) {
    is KtDeclarationWithBody -> bodyExpression
    is KtAnonymousInitializer -> body
    else -> null
}

// In the signature of a lambda or anonymous function that this untyped expression body can return.
private fun PsiElement.isInExposedSignature(scope: KtDeclaration, bindingContext: BindingContext): Boolean {
    val body = (scope as? KtDeclarationWithBody)?.takeIf { it.hasUntypedExpressionBody() }?.bodyExpression
    val function = getStrictParentOfType<KtFunction>()?.takeIf { it is KtFunctionLiteral || it.name == null }
    val value = (function as? KtFunctionLiteral)?.parent ?: function
    return body != null && value != null && body.valueSources(bindingContext).any { it == value }
}

private fun KtDeclarationWithBody.hasUntypedExpressionBody(): Boolean = !hasBlockBody() && when (this) {
    is KtNamedFunction -> typeReference == null
    is KtPropertyAccessor -> isGetter && returnTypeReference == null && property.typeReference == null
    else -> false
}
