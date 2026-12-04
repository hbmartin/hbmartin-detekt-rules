package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker

// Kotlin records the resulting smart-cast type, but not the PSI that established it. Require a reportable `is` test
// or `as` cast of the same stable reference earlier in the declaration that contains the use, however that check is
// written. A contract from another declaration does not prove that a type reference here reports. An unrelated check
// of the same reference in this declaration is taken to establish the cast, so a contract can then go unnoticed.
internal fun KtNameReferenceExpression.hasReportableSmartCast(
    bindingContext: BindingContext,
    reportableType: (KtTypeReference) -> KotlinType?,
): Boolean {
    val reference = getQualifiedExpressionForSelector() ?: this
    val cast = bindingContext[BindingContext.SMARTCAST, reference] ?: bindingContext[BindingContext.SMARTCAST, this]
    // K1 can infer a narrowed call receiver, such as an intersection, without recording a SMARTCAST on the expression.
    val narrowedType = cast?.defaultType ?: (reference.parent as? KtQualifiedExpression)
        ?.takeIf { it.receiverExpression == reference }
        ?.selectorExpression
        ?.getResolvedCall(bindingContext)
        ?.run { resultingDescriptor.declaredReceiverType }
        ?: return false
    return reference.smartCastTypeReferences(bindingContext).mapNotNull(reportableType)
        .any { KotlinTypeChecker.DEFAULT.isSubtypeOf(narrowedType, it) }
}

// The types of the `is` tests, `as` casts, and `when` subject patterns of this reference that start before it, in the
// outermost declaration within its class or file: smart casts reach into nested lambdas and local functions.
private fun KtExpression.smartCastTypeReferences(bindingContext: BindingContext): Sequence<KtTypeReference> {
    val path = stableReferencePath(bindingContext)
    val scope = parents.takeWhile { it !is KtFile && (it as? KtClassOrObject)?.isLocal != false }
        .filterIsInstance<KtDeclaration>()
        .lastOrNull()
    val checks = scope?.collectDescendantsOfType<KtElement> { element ->
        element.isTypeCheck && element.textRange.startOffset < textRange.startOffset
    }.orEmpty()
    return checks.asSequence()
        .mapNotNull { it.typeCheck(bindingContext) }
        .filter { (checked, _) -> path != null && checked == path }
        .map { (_, type) -> type }
}

// The checked reference's path and the type an `is` test, `as` cast, or `when` subject pattern checks it against.
private fun KtElement.typeCheck(bindingContext: BindingContext): Pair<List<DeclarationDescriptor>?, KtTypeReference>? {
    val subject = when (this) {
        is KtIsExpression -> leftHandSide.stableReferencePath(bindingContext)
        is KtBinaryExpressionWithTypeRHS -> left.stableReferencePath(bindingContext)
            .takeIf { operationReference.getReferencedNameElementType() in CAST_TOKENS }
        is KtWhenConditionIsPattern -> (parent?.parent as? KtWhenExpression)?.subjectPath(bindingContext)
        else -> null
    }
    val type = when (this) {
        is KtIsExpression -> typeReference
        is KtBinaryExpressionWithTypeRHS -> right
        is KtWhenConditionIsPattern -> typeReference
        else -> null
    }
    return type?.let { subject to it }
}

private val CAST_TOKENS = setOf(KtTokens.AS_KEYWORD, KtTokens.AS_SAFE)

private val KtElement.isTypeCheck: Boolean
    get() = this is KtIsExpression || this is KtBinaryExpressionWithTypeRHS || this is KtWhenConditionIsPattern

// `when (val y = x)` tests the new variable `y`, which the branches use.
private fun KtWhenExpression.subjectPath(bindingContext: BindingContext): List<DeclarationDescriptor>? =
    subjectVariable?.let { variable -> listOfNotNull(bindingContext[BindingContext.VARIABLE, variable]?.original) }
        ?: subjectExpression?.stableReferencePath(bindingContext)

// Include the receiver path so a test of one instance's property cannot cover a use on a different instance. A local
// `var` is smart cast only while it is stable, but a `var` property never is.
private fun KtExpression.stableReferencePath(bindingContext: BindingContext): List<DeclarationDescriptor>? {
    val expression = KtPsiUtil.deparenthesize(this)
    val qualified = expression as? KtQualifiedExpression
    val selector = (qualified?.selectorExpression ?: expression) as? KtNameReferenceExpression
    val variable = selector?.referencedVariable(bindingContext)
        ?.takeUnless { it.isVar && it is PropertyDescriptor }
        ?: return null
    val implicit = selector.getResolvedCall(bindingContext)?.run {
        (extensionReceiver ?: dispatchReceiver) as? ImplicitReceiver
    }
    return if (qualified != null) {
        qualified.receiverExpression.receiverPath(bindingContext)?.plus(variable.original)
    } else {
        listOfNotNull(implicit?.declarationDescriptor, variable.original)
    }
}

// An explicit `this` names the declaration whose receiver it is, as an implicit receiver does.
private fun KtExpression.receiverPath(bindingContext: BindingContext): List<DeclarationDescriptor>? =
    (KtPsiUtil.deparenthesize(this) as? KtThisExpression)
        ?.let { bindingContext[BindingContext.THIS_REFERENCE_TARGET, it.instanceReference]?.containingDeclaration }
        ?.let(::listOf)
        ?: stableReferencePath(bindingContext)
