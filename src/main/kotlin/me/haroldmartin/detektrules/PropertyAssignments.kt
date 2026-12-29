package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.successfulVariableAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaBackingFieldSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtUnaryExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import java.util.IdentityHashMap

// The values a file assigns to its properties, for facts that hold only if every value a property takes has them.
internal class PropertyAssignments(private val session: KaSession) {
    // A null value stands for a write whose value isn't visible, such as `+=` or a reference to the property.
    @Suppress("AvoidMutableCollections")
    private val writesByFile = IdentityHashMap<KtFile, Map<PsiElement, List<KtExpression?>>>()

    // The values assigned after the initializer, or null if some may be missing: another file can write to a `var` that
    // it can see, and a setter can store something else.
    fun valuesOf(property: KtProperty): List<KtExpression>? {
        val setter = property.setter
        val isWrittenOnlyHere = property.isLocal || property.isPrivate() || setter?.isPrivate() == true
        return when {
            !property.isVar -> emptyList()
            !isWrittenOnlyHere || setter?.hasBody() == true -> null
            else -> writes(property.containingKtFile)[property].orEmpty().takeUnless { null in it }?.filterNotNull()
        }
    }

    private fun writes(file: KtFile): Map<PsiElement, List<KtExpression?>> = writesByFile.getOrPut(file) {
        file.collectDescendantsOfType<KtExpression>()
            .mapNotNull(::writeOf)
            .groupBy(keySelector = { it.first }, valueTransform = { it.second })
    }

    private fun writeOf(expression: KtExpression): Pair<PsiElement, KtExpression?>? = when (expression) {
        is KtBinaryExpression -> {
            val value = expression.right?.takeIf { expression.operationToken == KtTokens.EQ }
            expression.takeIf { it.operationToken in KtTokens.ALL_ASSIGNMENTS }?.let { target(it.left)?.to(value) }
        }

        is KtUnaryExpression -> {
            expression.takeIf { it.operationToken in INCREMENTS }?.let { target(it.baseExpression)?.to(null) }
        }

        is KtCallableReferenceExpression -> {
            session.resolvedCallable(expression).writtenProperty()?.to(null)
        }

        else -> {
            null
        }
    }

    private fun target(expression: KtExpression?): PsiElement? {
        val written = KtPsiUtil.deparenthesize(expression)
        val name = if (written is KtQualifiedExpression) written.selectorExpression else written
        return with(session) { name?.resolveToCall()?.successfulVariableAccessCall()?.symbol }.writtenProperty()
    }
}

private fun KaCallableSymbol?.writtenProperty(): PsiElement? =
    if (this is KaBackingFieldSymbol) owningProperty.psi else this?.psi

private val INCREMENTS = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)
