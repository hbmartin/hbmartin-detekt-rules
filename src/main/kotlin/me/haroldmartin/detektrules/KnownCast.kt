package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents

// The casts that have succeeded whenever control reaches the element. They stand in an earlier statement of an
// enclosing block or in a condition that is known there.
internal fun KaSession.dominatingCasts(element: KtElement): Sequence<KtBinaryExpressionWithTypeRHS> {
    val statements = element.parents.filterIsInstance<KtBlockExpression>().flatMap { block ->
        block.statements.asSequence().takeWhile { !it.isAncestor(element) }
    }
    val conditions = dominatingConditions(element).map { it.expression }
    return (statements + conditions).flatMap { it.withCertainParts() }.mapNotNull { succeededCast(it) }
}

// `list as T` throws when it fails, and `list as? T ?: return` leaves the block.
private fun KaSession.succeededCast(evaluated: KtElement): KtBinaryExpressionWithTypeRHS? {
    val elvis = (evaluated as? KtBinaryExpression)
        ?.takeIf { it.operationToken == KtTokens.ELVIS && alwaysExits(it.right) }
    val cast = if (elvis == null) evaluated else elvis.left?.let(KtPsiUtil::safeDeparenthesize)
    val operator = if (elvis == null) KtTokens.AS_KEYWORD else KtTokens.AS_SAFE
    return (cast as? KtBinaryExpressionWithTypeRHS)
        ?.takeIf { it.operationReference.getReferencedNameElementType() == operator }
}

private fun KtElement.withCertainParts(): Sequence<KtElement> =
    sequenceOf(this) + certainParts.asSequence().flatMap { it.withCertainParts() }

// The parts that are evaluated whenever the element is. A branch, a loop, or a function body may not run at all, and a
// failed cast in a `try` can be caught.
private val KtElement.certainParts: List<KtElement>
    get() = when (this) {
        is KtBinaryExpression -> listOfNotNull(left, right.takeIf { operationToken !in SHORT_CIRCUIT_OPERATORS })
        is KtSafeQualifiedExpression -> listOf(receiverExpression)
        is KtIfExpression -> listOfNotNull(condition)
        is KtWhenExpression -> listOfNotNull(subjectExpression)
        is KtLoopExpression, is KtTryExpression, is KtDeclarationWithBody, is KtClassOrObject -> emptyList()
        else -> children.filterIsInstance<KtElement>()
    }

private val SHORT_CIRCUIT_OPERATORS = setOf(KtTokens.ANDAND, KtTokens.OROR, KtTokens.ELVIS)
