package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationContainer
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.isExtensionDeclaration
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * Reports function-type (callback) parameters in functions. Callbacks mix concurrency paradigms
 * and are likely to lead to bugs or stalled threads, prefer suspend functions instead. Receiver
 * lambdas, extension functions, and inline functions can be permitted with the `allowReceivers`,
 * `allowExtensions`, and `allowInline` options, and `ignoreAnnotated: ['Composable']` permits
 * callbacks in composables. Nullable callbacks and typealiases declared in the same file count too.
 * Typealiases declared in other files don't, so that the rule works without type resolution.
 *
 * <noncompliant>
 * fun fetchThing(callback: (Thing) -> Unit) { }
 * </noncompliant>
 *
 * <compliant>
 * suspend fun fetchThing(): Thing = api.getThing()
 * </compliant>
 */
class NoCallbacksInFunctions(config: Config) :
    Rule(
        config,
        "Use coroutines instead of callbacks.",
    ) {
    @Suppress("BooleanPropertyNaming")
    @Configuration("allow function-type parameters with a receiver, e.g. `block: Builder.() -> Unit`")
    private val allowReceivers: Boolean by config(true)

    @Suppress("BooleanPropertyNaming")
    @Configuration("allow callbacks in extension functions")
    private val allowExtensions: Boolean by config(true)

    @Suppress("BooleanPropertyNaming")
    @Configuration("allow callbacks in inline functions")
    private val allowInline: Boolean by config(false)

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        if (allowExtensions && function.isExtensionDeclaration()) return
        if (allowInline && function.hasModifier(KtTokens.INLINE_KEYWORD)) return
        function.valueParameters
            .filter { it.isCallback() }
            .mapNotNull { it.typeReference?.text }
            .takeIf { it.isNotEmpty() }
            ?.let { callbacks ->
                report(
                    Finding(
                        entity = Entity.from(function),
                        message = "${function.name ?: "Function"} should not have callbacks: " +
                            callbacks.joinToString(),
                    ),
                )
            }
    }

    private fun KtParameter.isCallback(): Boolean =
        typeReference?.typeElement.functionType()?.run { !allowReceivers || receiverTypeReference == null } == true
}

// The function type written here, or the one that a nullable type or a typealias in this file stands for.
private tailrec fun KtTypeElement?.functionType(followed: Set<KtTypeAlias> = emptySet()): KtFunctionType? =
    when (this) {
        is KtFunctionType -> {
            this
        }

        is KtNullableType -> {
            innerType.functionType(followed)
        }

        is KtUserType -> {
            val alias = typeAliasInFile()?.takeUnless { it in followed }
            alias?.getTypeReference()?.typeElement.functionType(followed + setOfNotNull(alias))
        }

        else -> {
            null
        }
    }

private fun KtUserType.typeAliasInFile(): KtTypeAlias? = referencedName
    ?.takeIf { qualifier == null }
    ?.let { name -> parents.firstNotNullOfOrNull { it.declaredType(name) } } as? KtTypeAlias

// The type parameter, class, or typealias that this element declares directly under this name.
private fun PsiElement.declaredType(name: String): KtNamedDeclaration? {
    val typeParameters = (this as? KtTypeParameterListOwner)?.typeParameters.orEmpty()
    val members = (this as? KtDeclarationContainer)?.declarations.orEmpty()
        .filter { it is KtClassOrObject || it is KtTypeAlias }
    return (typeParameters + members).filterIsInstance<KtNamedDeclaration>().firstOrNull { it.name == name }
}
