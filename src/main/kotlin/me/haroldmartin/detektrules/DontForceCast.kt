package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtIntersectionType
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeParameter
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Reports unsafe casts with `as`, which throw `ClassCastException` when the value has an
 * unexpected type. Prefer safely casting with `as?` and handling the `null` case.
 *
 * A type parameter that isn't `reified` is erased at runtime, so neither `as T` nor `as? T` checks
 * it, and a wrong value fails later where it is used. Use a `reified` type parameter or
 * `KClass.safeCast` for these casts instead.
 *
 * <noncompliant>
 * val name = thing as String
 * </noncompliant>
 *
 * <compliant>
 * val name = thing as? String ?: "unknown"
 * </compliant>
 */
class DontForceCast(config: Config) :
    Rule(
        config,
        "Do not use unsafe casts, safely cast with as? instead.",
    ) {
    override fun visitReferenceExpression(expression: KtReferenceExpression) {
        super.visitReferenceExpression(expression)
        if (expression.text == "as") {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "`${expression.parent.text}` ${advice(expression.parent)}",
                ),
            )
        }
    }

    private fun advice(cast: PsiElement): String =
        (cast as? KtBinaryExpressionWithTypeRHS)?.erasedTypeParameterName()?.let { typeParameter ->
            "is an unchecked cast: $typeParameter is erased at runtime, so as? can't check it either. " +
                "Use a reified type parameter or KClass.safeCast instead."
        } ?: "is an unsafe cast that can fail at runtime. Use as? and handle null with ?: or an explicit check."
}

private fun KtBinaryExpressionWithTypeRHS.erasedTypeParameterName(): String? =
    right?.typeElement.unqualifiedName()?.takeIf { name ->
        val typeParameter = resolveUnqualifiedTypeInFile(name) as? KtTypeParameter
        typeParameter?.hasModifier(KtTokens.REIFIED_KEYWORD) == false
    }

private tailrec fun KtTypeElement?.unqualifiedName(): String? = when (this) {
    is KtNullableType -> innerType.unqualifiedName()
    is KtIntersectionType -> getLeftTypeRef()?.typeElement.unqualifiedName()
    is KtUserType -> referencedName.takeIf { qualifier == null && typeArgumentList == null }
    else -> null
}
