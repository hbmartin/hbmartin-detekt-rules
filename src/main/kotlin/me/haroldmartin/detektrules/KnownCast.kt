package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtDoWhileExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtModifierList
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.KtWhileExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import java.util.IdentityHashMap

private typealias SafeCastAliases = Map<String, List<Pair<KtProperty, KtBinaryExpressionWithTypeRHS>>>

// The casts that have succeeded whenever control reaches `element`: earlier statements of enclosing blocks, earlier
// subexpressions in enclosing constructs (`when` subjects, `for` ranges, `while` conditions, receivers, arguments),
// known conditions, and safe-call chains whose receiver must be non-null for `element` to run.
@Suppress("AvoidMutableCollections")
internal fun KaSession.dominatingCasts(
    element: KtElement,
    conditions: List<KnownCondition>,
): Sequence<KtBinaryExpressionWithTypeRHS> = sequence {
    val ancestors = element.parents.toList().asReversed()
    val seen = IdentityHashMap<KtElement, Boolean>()
    val stack = ArrayDeque<KtElement>()
    val aliases = mutableMapOf<String, MutableList<Pair<KtProperty, KtBinaryExpressionWithTypeRHS>>>()

    val roots = ancestors.asSequence().flatMap { precedingExpressions(it, element) } +
        conditions.asSequence().map { it.expression }

    for (root in roots) {
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (seen.put(node, true) != null) continue
            recordLocalSafeCastAlias(node, aliases)
            succeededCast(node, aliases)?.let { yield(it) }
            node.certainParts.asReversed().forEach(stack::addLast)
        }
    }

    for (known in conditions) {
        nonNullExpression(known)?.let { provenSafeCast(it, aliases) }?.let { yield(it) }
    }

    for (ancestor in ancestors) {
        nonNullSafeReceiver(ancestor, element)?.let { provenSafeCast(it, aliases) }?.let { yield(it) }
    }
}

// The receiver of a safe call or safe assignment that must be non-null for `element` to run.
private fun nonNullSafeReceiver(ancestor: PsiElement, element: KtElement): KtExpression? = when (ancestor) {
    is KtSafeQualifiedExpression -> {
        ancestor.receiverExpression.takeIf { ancestor.selectorExpression?.isAncestor(element) == true }
    }

    is KtBinaryExpression -> {
        (ancestor.left as? KtSafeQualifiedExpression)
            ?.takeIf { ancestor.isSafeAssignment && ancestor.right?.isAncestor(element) == true }
            ?.receiverExpression
    }

    else -> {
        null
    }
}

@Suppress("AvoidMutableCollections")
private fun KaSession.recordLocalSafeCastAlias(
    node: KtElement,
    aliases: MutableMap<String, MutableList<Pair<KtProperty, KtBinaryExpressionWithTypeRHS>>>,
) {
    val property = (node as? KtProperty)?.takeIf { it.isLocal && !it.isVar && !it.hasDelegate() }
    val name = property?.name
    val aliased = name?.let { provenSafeCast(property.initializer, aliases) }
    if (name != null && aliased != null) {
        aliases.getOrPut(name) { mutableListOf() }.add(property to aliased)
    }
}

// Subexpressions of `ancestor` guaranteed to have been evaluated before `element` is reached.
private fun precedingExpressions(ancestor: PsiElement, element: KtElement): Sequence<KtElement> = when (ancestor) {
    is KtBlockExpression -> {
        earlierStatementsIn(ancestor, element)
    }

    is KtWhenExpression -> {
        listOfNotNull(ancestor.subjectExpression)
            .takeIf { ancestor.subjectExpression?.isAncestor(element) == false }
            .orEmpty()
            .asSequence()
    }

    is KtForExpression -> {
        listOfNotNull(ancestor.loopRange)
            .takeIf { ancestor.body?.isAncestor(element) == true }
            .orEmpty()
            .asSequence()
    }

    is KtWhileExpression -> {
        listOfNotNull(ancestor.condition)
            .takeIf { ancestor.body?.isAncestor(element) == true }
            .orEmpty()
            .asSequence()
    }

    is KtQualifiedExpression -> {
        val receiver = ancestor.receiverExpression.takeIf { ancestor.selectorExpression?.isAncestor(element) == true }
        if (ancestor is KtSafeQualifiedExpression) {
            receiver?.evaluatedSafeChainParts.orEmpty()
        } else {
            listOfNotNull(receiver).asSequence()
        }
    }

    is KtBinaryExpression -> {
        val left = ancestor.left.takeIf { ancestor.right?.isAncestor(element) == true }
        if (ancestor.isSafeAssignment) {
            left?.evaluatedSafeChainParts.orEmpty()
        } else {
            listOfNotNull(left).asSequence()
        }
    }

    is KtValueArgumentList -> {
        ancestor.arguments.asSequence().takeWhile { !it.isAncestor(element) }
    }

    is KtCallExpression -> {
        precedingCallParts(ancestor, element)
    }

    is KtArrayAccessExpression -> {
        precedingArrayAccessParts(ancestor, element)
    }

    is KtStringTemplateExpression -> {
        ancestor.entries.asSequence().takeWhile { !it.isAncestor(element) }
    }

    else -> {
        emptySequence()
    }
}

private fun precedingCallParts(call: KtCallExpression, element: KtElement): Sequence<KtElement> = when {
    call.valueArgumentList?.isAncestor(element) == true -> {
        listOfNotNull(call.calleeExpression).asSequence()
    }

    call.lambdaArguments.any { it.isAncestor(element) } -> {
        listOfNotNull(call.calleeExpression, call.valueArgumentList).asSequence() +
            call.lambdaArguments.asSequence().takeWhile { !it.isAncestor(element) }
    }

    else -> {
        emptySequence()
    }
}

private fun precedingArrayAccessParts(access: KtArrayAccessExpression, element: KtElement): Sequence<KtElement> =
    if (access.indicesNode.isAncestor(element)) {
        listOfNotNull(access.arrayExpression).asSequence() +
            access.indexExpressions.asSequence().takeWhile { !it.isAncestor(element) }
    } else {
        emptySequence()
    }

// `list as T`, `list as? T ?: return`, `(list as? T)?.clear() ?: return`, `(list as? T)!!`, or
// `requireNotNull`/`checkNotNull` on such a safe cast (directly or through a local `val`).
private fun KaSession.succeededCast(evaluated: KtElement, aliases: SafeCastAliases): KtBinaryExpressionWithTypeRHS? =
    when (evaluated) {
        is KtBinaryExpressionWithTypeRHS -> {
            evaluated.takeIf { it.operationReference.getReferencedNameElementType() == KtTokens.AS_KEYWORD }
        }

        is KtBinaryExpression -> {
            if (evaluated.operationToken == KtTokens.ELVIS) {
                provenSafeCast(evaluated.left, aliases)?.takeIf { alwaysExits(evaluated.right) }
            } else {
                null
            }
        }

        is KtPostfixExpression -> {
            if (evaluated.operationToken == KtTokens.EXCLEXCL) {
                provenSafeCast(evaluated.baseExpression, aliases)
            } else {
                null
            }
        }

        is KtCallExpression -> {
            notNullRequirementCast(evaluated, aliases)
        }

        else -> {
            null
        }
    }

private fun KaSession.notNullRequirementCast(
    call: KtCallExpression,
    aliases: SafeCastAliases,
): KtBinaryExpressionWithTypeRHS? {
    val hasCandidate = call.valueArguments.any { hasSafeCastCandidate(it.getArgumentExpression(), aliases) }
    val resolved = if (hasCandidate) {
        resolvedFunctionCall(call)?.takeIf { it.symbol.fqNameString in NOT_NULL_REQUIREMENT_FQ_NAMES }
    } else {
        null
    }
    return resolved?.argumentFor(NOT_NULL_VALUE_PARAMETER)?.let { provenSafeCast(it, aliases) }
}

// Cheap syntactic check before resolving a call to `requireNotNull` / `checkNotNull`.
private tailrec fun hasSafeCastCandidate(expression: KtExpression?, aliases: SafeCastAliases): Boolean =
    when (val plain = expression?.let(KtPsiUtil::safeDeparenthesize)) {
        is KtBinaryExpressionWithTypeRHS -> {
            plain.operationReference.getReferencedNameElementType() == KtTokens.AS_SAFE
        }

        is KtSafeQualifiedExpression -> {
            hasSafeCastCandidate(plain.receiverExpression, aliases)
        }

        is KtNameReferenceExpression -> {
            aliases.isNotEmpty() && plain.getReferencedName() in aliases
        }

        else -> {
            false
        }
    }

// A safe cast whose failure makes `expression` evaluate to `null`, so a non-null result proves the cast succeeded:
// `list as? T`, `(list as? T)?.a?.b`, or a local `val` initialized with one. Only `?.` preserves `null`; a `.`
// extension on `Any?` might return a non-null value for `null`.
private tailrec fun KaSession.provenSafeCast(
    expression: KtExpression?,
    aliases: SafeCastAliases,
): KtBinaryExpressionWithTypeRHS? = when (val plain = expression?.let(KtPsiUtil::safeDeparenthesize)) {
    is KtBinaryExpressionWithTypeRHS -> {
        plain.takeIf { it.operationReference.getReferencedNameElementType() == KtTokens.AS_SAFE }
    }

    is KtSafeQualifiedExpression -> {
        provenSafeCast(plain.receiverExpression, aliases)
    }

    is KtNameReferenceExpression -> {
        val candidates = aliases[plain.getReferencedName()]
        val resolvedPsi = candidates?.let { resolvedVariable(plain)?.psi }
        candidates?.firstOrNull { (property, _) -> property == resolvedPsi }?.second
    }

    else -> {
        null
    }
}

// The expression that `known` proves is not `null`, e.g. `m != null` when met or `m == null` when not.
private fun nonNullExpression(known: KnownCondition): KtExpression? {
    val tokens = if (known.isMet) NOT_EQUAL_TOKENS else EQUAL_TOKENS
    val binary = (known.expression as? KtBinaryExpression)?.takeIf { it.operationToken in tokens }
    val left = binary?.left?.let(KtPsiUtil::safeDeparenthesize)
    val right = binary?.right?.let(KtPsiUtil::safeDeparenthesize)
    return when {
        left != null && KtPsiUtil.isNullConstant(left) -> right
        right != null && KtPsiUtil.isNullConstant(right) -> left
        else -> null
    }
}

// The parts that are evaluated whenever the element is. A branch, a `do-while` loop, or a function body may not run
// at all, a failed cast in a `try` can be caught, and type/modifier/annotation nodes hold no evaluated casts.
private val KtElement.certainParts: List<KtElement>
    get() = when {
        isSkippedPart -> emptyList()
        this is KtBinaryExpression -> listOfNotNull(left, right.takeUnless { isRightSkippable })
        this is KtSafeQualifiedExpression -> listOf(receiverExpression)
        this is KtIfExpression -> listOfNotNull(condition)
        this is KtWhenExpression -> listOfNotNull(subjectExpression)
        this is KtForExpression -> listOfNotNull(loopRange)
        this is KtWhileExpression -> listOfNotNull(condition)
        else -> children.filterIsInstance<KtElement>()
    }

private val KtElement.isSkippedPart: Boolean
    get() = this is KtDoWhileExpression ||
        this is KtTryExpression ||
        this is KtDeclarationWithBody ||
        this is KtClassOrObject ||
        this is KtTypeReference ||
        this is KtModifierList ||
        this is KtAnnotationEntry

private val KtBinaryExpression.isRightSkippable: Boolean
    get() = operationToken in SHORT_CIRCUIT_OPERATORS || isSafeAssignment

// `a?.b = c` and `a?.b += c` do not evaluate `c` when `a` is `null`. `(a?.b) += c` does, since it can call a
// `plusAssign` that takes a `null` receiver.
private val KtBinaryExpression.isSafeAssignment: Boolean
    get() = operationToken in KtTokens.ALL_ASSIGNMENTS && left is KtSafeQualifiedExpression

// Parts of a `?.` chain whose result is known to be non-null: every receiver and selector along leading `?.` steps
// ran, left to right. Stops at any `.` call since an extension on `Any?` can turn `null` back into a non-null value.
private val KtExpression.evaluatedSafeChainParts: Sequence<KtElement>
    get() {
        val steps = generateSequence(KtPsiUtil.safeDeparenthesize(this)) { current ->
            (current as? KtSafeQualifiedExpression)?.run { KtPsiUtil.safeDeparenthesize(receiverExpression) }
        }.toList().asReversed()
        return steps.asSequence().flatMap { step ->
            if (step is KtSafeQualifiedExpression) {
                listOfNotNull(step.selectorExpression).asSequence()
            } else {
                sequenceOf(step)
            }
        }
    }

private val SHORT_CIRCUIT_OPERATORS = setOf(KtTokens.ANDAND, KtTokens.OROR, KtTokens.ELVIS)

private val EQUAL_TOKENS = setOf(KtTokens.EQEQ, KtTokens.EQEQEQ)

private val NOT_EQUAL_TOKENS = setOf(KtTokens.EXCLEQ, KtTokens.EXCLEQEQEQ)

private val NOT_NULL_REQUIREMENT_FQ_NAMES = setOf("kotlin.requireNotNull", "kotlin.checkNotNull")

private const val NOT_NULL_VALUE_PARAMETER = "value"
