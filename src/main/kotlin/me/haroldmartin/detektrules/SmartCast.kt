package me.haroldmartin.detektrules

import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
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
    bindingContext: BindingContext,
    reportableType: (KtTypeReference) -> KotlinType?,
) {
    private val checks = declaration.collectDescendantsOfType<KtElement> { it.isTypeCheck }
        .mapNotNull { element ->
            element.typeCheck(bindingContext)?.let { (path, reference) ->
                reportableType(reference)?.let { Check(path, it, element) }
            }
        }
        .groupBy { it.path }
        .mapValues { (_, checks) ->
            checks.groupBy { it.type }.mapValues { (_, matches) -> matches.sortedBy { it.end } }
        }

    private val writes = declaration.collectDescendantsOfType<KtExpression>()
        .mapNotNull { expression -> expression.writtenVariable(bindingContext)?.let { it to expression } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (variable, expressions) -> Writes(variable, expressions) }

    fun covers(reference: KtExpression, path: List<DeclarationDescriptor>, type: KotlinType): Boolean {
        val candidates = checks[path] ?: return false
        val mutations = path.mapNotNull(writes::get)
        val lastWrite = mutations.fold(NO_WRITE) { offset, writes ->
            maxOf(offset, writes.latestBefore(reference))
        }
        val useOffset = reference.textRange.startOffset
        val regions = if (mutations.isEmpty()) emptySet() else reference.conditionalRegions()
        val writtenLoops = mutations.flatMap { it.loops }.filter { it in regions }.toSet()
        return candidates.any { (checked, matches) ->
            val index = matches.binarySearchBy(useOffset) { it.end }.precedingIndex()
            val earlierChecks = matches.subList(0, index + 1).asReversed().asSequence()
            KotlinTypeChecker.DEFAULT.isSubtypeOf(type, checked) && earlierChecks
                .takeWhile { it.end > lastWrite }
                .any { check ->
                    mutations.isEmpty() || regions.containsAll(check.regions) && check.regions.containsAll(writtenLoops)
                }
        }
    }

    private class Check(val path: List<DeclarationDescriptor>, val type: KotlinType, element: KtElement) {
        val end = element.textRange.endOffset
        val regions by lazy(LazyThreadSafetyMode.NONE) { element.conditionalRegions() }
    }
}

private const val NO_WRITE = -1

private class Writes(variable: DeclarationDescriptor, expressions: List<KtExpression>) {
    private val offsets = expressions.map { it.textRange.endOffset }.sorted()
    private val declaration = DescriptorToSourceUtils.descriptorToDeclaration(variable)
    private val scope = (declaration as? KtElement)?.executionScope()
    private val hasCapturedWrite = expressions.any { it.executionScope() != scope }
    val loops = expressions.flatMap { it.parents.filterIsInstance<KtLoopExpression>().toList() }.toSet()

    fun latestBefore(reference: KtExpression): Int {
        val index = offsets.binarySearch(reference.textRange.startOffset).precedingIndex()
        val isUnordered = hasCapturedWrite || scope != reference.executionScope()
        return if (isUnordered) Int.MAX_VALUE else offsets.getOrNull(index) ?: NO_WRITE
    }
}

private fun KtElement.executionScope(): KtDeclarationWithBody? =
    parents.filterIsInstance<KtDeclarationWithBody>().firstOrNull()

private fun Int.precedingIndex(): Int = if (this >= 0) this else -this - 2

// A check confined to a branch cannot cover a changed value after the branches rejoin.
private fun KtElement.conditionalRegions(): Set<KtElement> = parents.mapNotNull { parent ->
    when (parent) {
        is KtIfExpression -> {
            listOfNotNull(parent.then, parent.`else`).firstOrNull { it.isAncestor(this, strict = false) }
        }
        is KtWhenEntry, is KtLoopExpression, is KtCatchClause -> {
            parent
        }
        is KtBinaryExpression -> {
            parent.right?.takeIf {
                parent.operationToken in CONDITIONAL_RIGHT_OPERANDS && it.isAncestor(this, strict = false)
            }
        }
        else -> {
            null
        }
    }
}.toSet()

private val CONDITIONAL_RIGHT_OPERANDS = setOf(KtTokens.ANDAND, KtTokens.OROR, KtTokens.ELVIS)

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
