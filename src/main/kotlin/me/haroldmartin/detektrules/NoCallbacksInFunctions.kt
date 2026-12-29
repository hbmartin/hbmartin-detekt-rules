package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.isExtensionDeclaration

/**
 * Reports function-type (callback) parameters in functions. Callbacks mix concurrency paradigms
 * and are likely to lead to bugs or stalled threads, prefer suspend functions instead. Receiver
 * lambdas, extension functions, and inline functions can be permitted with the `allowReceivers`,
 * `allowExtensions`, and `allowInline` options, and `ignoreAnnotated: ['Composable']` permits
 * callbacks in composables. Nullable callbacks and typealiases declared in the same file (including
 * nested, inherited, companion-object, and explicitly imported or aliased typealiases) count too.
 * Package-qualified references and typealiases declared in other files don't, so that the rule
 * works without type resolution. Because superclasses and imports from other files can't be read,
 * a type inherited from another file won't hide a same-file typealias, and an imported non-type
 * (including a top-level one in this package) can hide one.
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
            val alias = (resolveTypeInFile() as? KtTypeAlias)?.takeUnless { it in followed } ?: return null
            alias.getTypeReference()?.typeElement.functionType(followed + alias)
        }

        else -> {
            null
        }
    }
