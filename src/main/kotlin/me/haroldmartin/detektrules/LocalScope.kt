package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.psiUtil.getStrictParentOfType
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getType
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.typeUtil.makeNotNullable

// Private declarations and the bodies of functions, lambdas, accessors, and `init` blocks are local scope. A lambda's
// signature is exposed by the nearest declaration whose inferred type includes the lambda's type, e.g.
// `fun handlers() = listOf({ items: MutableList<Int> -> items.size })`, so it is local only if that declaration is.
internal fun PsiElement.isInPrivateOrLocalScope(bindingContext: BindingContext): Boolean {
    val exposing = exposingDeclaration(bindingContext)
    val isLocal = exposing?.isInPrivateOrLocalScope(bindingContext)
        ?: parents.filterIsInstance<KtDeclaration>().any { it.scopeBody()?.isAncestor(this, strict = false) == true }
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

// The declaration whose inferred type includes the lambda or anonymous function in whose signature this is.
private fun PsiElement.exposingDeclaration(bindingContext: BindingContext): KtDeclaration? {
    val function = getStrictParentOfType<KtFunction>()
        ?.takeIf { it.isFunctionValue && it.bodyExpression?.isAncestor(this, strict = false) != true }
    val value = (function as? KtFunctionLiteral)?.parent as? KtExpression ?: function
    val valueType = value?.getType(bindingContext)
    val declaration = function?.run { parents.filterIsInstance<KtDeclaration>().firstOrNull { !it.isFunctionValue } }
    val declaredType = declaration?.inferredType(bindingContext)
    return declaration.takeIf { valueType != null && declaredType?.includes(valueType) == true }
}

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

// This type, or one of its type arguments at any depth, is the given type.
private fun KotlinType.includes(type: KotlinType): Boolean =
    KotlinTypeChecker.DEFAULT.equalTypes(makeNotNullable(), type.makeNotNullable()) ||
        arguments.any { !it.isStarProjection && it.type.includes(type) }
