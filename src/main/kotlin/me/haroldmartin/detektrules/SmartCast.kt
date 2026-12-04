package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUnaryExpression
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

// Kotlin records the resulting type. Look for an earlier reportable check of the same value in this declaration.
internal fun KtNameReferenceExpression.hasReportableSmartCast(flow: MutableValueFlow): Boolean {
    val bindingContext = flow.bindingContext
    val reference = getQualifiedExpressionForSelector() ?: this
    val path = reference.stableReferencePath(bindingContext)
    val cast = bindingContext[BindingContext.SMARTCAST, reference] ?: bindingContext[BindingContext.SMARTCAST, this]
    // K1 can infer a narrowed call receiver, such as an intersection, without recording a SMARTCAST on the expression.
    val narrowedType = cast?.defaultType ?: (reference.parent as? KtQualifiedExpression)
        ?.takeIf { it.receiverExpression == reference }
        ?.selectorExpression
        ?.getResolvedCall(bindingContext)
        ?.run { resultingDescriptor.declaredReceiverType }
    val scope = reference.parents.takeWhile { it !is KtFile && (it as? KtClassOrObject)?.isLocal != false }
        .filterIsInstance<KtDeclaration>()
        .lastOrNull()
    return if (path != null && narrowedType != null && scope != null) {
        flow.smartCastIndex(scope).covers(reference, path, narrowedType)
    } else {
        false
    }
}

// One index per declaration. Types and writes are resolved once, with offsets sorted for lookups.
internal class SmartCastIndex(
    declaration: KtDeclaration,
    flow: MutableValueFlow,
    reportableType: (KtTypeReference) -> KotlinType?,
    isReportedValue: (KtExpression) -> Boolean,
) {
    private val checks = declaration.collectDescendantsOfType<KtElement> { it.isTypeCheck }
        .mapNotNull { element ->
            element.typeCheck(flow.bindingContext)?.let { (path, reference) ->
                reportableType(reference)?.let { type ->
                    Check(path = path, type = type, element = element, bindingContext = flow.bindingContext)
                }
            }
        }
        .groupBy { it.path }
        .mapValues { (_, checks) ->
            checks.groupBy { it.type }.mapValues { (_, matches) -> matches.sortedBy { it.end } }
        }

    // Every assignment requires checking placement. A write of an already reported value does not invalidate a check
    // that reached the use, but its own cast may have run in a different branch.
    private val writes = declaration.collectDescendantsOfType<KtExpression>()
        .mapNotNull { expression ->
            expression.writtenVariable(flow.bindingContext)?.let { it to expression }
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, expressions) ->
            Writes(expressions.filterNot { it.assignsReportedValue(flow, isReportedValue) })
        }

    fun covers(reference: KtExpression, path: List<DeclarationDescriptor>, type: KotlinType): Boolean {
        val candidates = checks[path] ?: return false
        val mutations = path.mapNotNull(writes::get)
        val lastWrite = mutations.fold(NO_WRITE) { offset, writes ->
            maxOf(offset, writes.latestBefore(reference))
        }
        val useOffset = reference.textRange.startOffset
        val regions = if (mutations.isEmpty()) emptySet() else reference.conditionalRegions()
        val writtenRepeats = mutations.flatMap { it.repeats }.filter { it in regions }.toSet()
        return candidates.any { (checked, matches) ->
            val index = matches.binarySearchBy(useOffset) { it.end }.precedingIndex()
            val earlierChecks = matches.subList(0, index + 1).asReversed().asSequence()
            KotlinTypeChecker.DEFAULT.isSubtypeOf(type, checked) && earlierChecks
                .takeWhile { it.end > lastWrite }
                .any { check ->
                    mutations.isEmpty() || check.placement.covers(reference, regions, writtenRepeats)
                }
        }
    }

    private class Check(
        val path: List<DeclarationDescriptor>,
        val type: KotlinType,
        element: KtElement,
        bindingContext: BindingContext,
    ) {
        val end = element.textRange.endOffset
        val placement by lazy(LazyThreadSafetyMode.NONE) { CheckPlacement(element, bindingContext) }
    }
}

private const val NO_WRITE = -1

// Writes are ordered by their text. A loop or a lambda around a write can run it again after a later use's check, so
// those are the write's repeat regions.
private class Writes(expressions: List<KtExpression>) {
    private val offsets = expressions.map { it.textRange.endOffset }.sorted()
    val repeats = expressions.flatMap { write ->
        write.parents.filterIsInstance<KtElement>()
            .filter { it is KtLoopExpression || it is KtDeclarationWithBody }
            .toList()
    }.toSet()

    fun latestBefore(reference: KtExpression): Int =
        offsets.getOrNull(offsets.binarySearch(reference.textRange.startOffset).precedingIndex()) ?: NO_WRITE
}

private fun Int.precedingIndex(): Int = if (this >= 0) this else -this - 2

private fun KtExpression.writtenVariable(bindingContext: BindingContext): DeclarationDescriptor? {
    val target = when (this) {
        is KtBinaryExpression -> left.takeIf { KtTokens.ALL_ASSIGNMENTS.contains(operationToken) }
        is KtUnaryExpression -> baseExpression.takeIf { operationToken in UPDATE_TOKENS }
        else -> null
    }
    return (KtPsiUtil.deparenthesize(target) as? KtNameReferenceExpression)?.referencedVariable(bindingContext)
        ?.takeIf { it.isVar }
        ?.original
}

// `x = value`, where every value the right side can supply was reported where it was made or cast.
private fun KtExpression.assignsReportedValue(
    flow: MutableValueFlow,
    isReportedValue: (KtExpression) -> Boolean,
): Boolean = this is KtBinaryExpression && operationToken == KtTokens.EQ &&
    right?.allValueOriginsCovered(flow, isCovered = isReportedValue) == true

private val UPDATE_TOKENS = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)

// The checked reference's path and the type an `is` test, `as` cast, or `when` subject pattern checks it against.
private fun KtElement.typeCheck(bindingContext: BindingContext): Pair<List<DeclarationDescriptor>, KtTypeReference>? {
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
    return if (type != null && subject != null) subject to type else null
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
