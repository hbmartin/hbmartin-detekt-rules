package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

// Every place in its scope that names a local variable.
internal fun KaSession.usesOf(variable: KtProperty): List<KtNameReferenceExpression> =
    variable.parent.collectDescendantsOfType<KtNameReferenceExpression> {
        it.getReferencedName() == variable.name && namedVariable(it)?.psi == variable
    }
