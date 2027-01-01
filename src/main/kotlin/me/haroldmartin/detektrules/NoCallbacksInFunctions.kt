package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Configuration
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import dev.detekt.api.valueOrNull
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.isExtensionDeclaration
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * Reports callback parameters. A callback can obscure when a result arrives or who handles an event.
 * Prefer a suspend function for an asynchronous result or a named interface for event handlers.
 *
 * Code that already follows that advice is not reported: a `suspend` function, whatever it takes,
 * and a parameter with a `suspend` function type such as `block: suspend () -> T`. Neither is an
 * `override`, which has to take what the declaration it overrides takes, or an `actual` function,
 * which has to take what its `expect` declaration takes; that declaration is reported where it is
 * written. Receiver lambdas, extension functions, and inline functions are permitted by default and
 * can be reported with the `allowReceivers`, `allowExtensions`, and `allowInline` options, and
 * callbacks in `@Composable` functions are allowed unless `ignoreAnnotated` overrides that default.
 *
 * Nullable callbacks and typealiases declared in the same file (including nested, inherited,
 * companion-object, and explicitly imported or aliased typealiases) count too. Package-qualified
 * references and typealiases declared in other files don't, so that the rule works without type
 * resolution. Because superclasses and imports from other files can't be read, a type inherited
 * from another file won't hide a same-file typealias, and an imported non-type (including a
 * top-level one in this package) can hide one. For the same reason the rule only reads function
 * parameters: a `fun interface` or a Java interface such as `Runnable`, a constructor parameter, and
 * a property are not reported.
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
        "Prefer suspend functions for asynchronous results or named interfaces for events.",
    ) {
    @Suppress("BooleanPropertyNaming")
    @Configuration("allow function-type parameters with a receiver, e.g. `block: Builder.() -> Unit`")
    private val allowReceivers: Boolean by config(true)

    @Suppress("BooleanPropertyNaming")
    @Configuration("allow callbacks in extension functions")
    private val allowExtensions: Boolean by config(true)

    @Suppress("BooleanPropertyNaming")
    @Configuration("allow callbacks in inline functions")
    private val allowInline: Boolean by config(true)

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        if (function.isExempt()) return
        function.valueParameters
            .filter { it.isCallback() }
            .mapNotNull { it.typeReference?.text }
            .takeIf { it.isNotEmpty() }
            ?.let { callbacks ->
                report(
                    Finding(
                        entity = Entity.from(function),
                        message = "${function.name ?: "Function"} should not have callbacks: " +
                            callbacks.joinToString() + ". Callbacks can obscure when work finishes. " +
                            "Use a suspend function for an asynchronous result or a named interface for events.",
                    ),
                )
            }
    }

    // A suspend function runs in a coroutine already, and neither an override nor an actual function can choose its
    // parameters.
    private fun KtNamedFunction.isExempt(): Boolean {
        val isAllowedExtension = allowExtensions && isExtensionDeclaration()
        val isAllowedInline = allowInline && hasModifier(KtTokens.INLINE_KEYWORD)
        val isDefaultComposable = config.valueOrNull<List<String>>(Config.IGNORE_ANNOTATED_KEY) == null &&
            DEFAULT_IGNORED_ANNOTATIONS.matches(this)
        return isAllowedExtension || isAllowedInline || isDefaultComposable || EXEMPT_MODIFIERS.any(::hasModifier)
    }

    private fun KtParameter.isCallback(): Boolean = typeReference?.typeElement.functionType()
        ?.run { !isSuspend && (!allowReceivers || receiverTypeReference == null) } == true
}

private val EXEMPT_MODIFIERS = listOf(KtTokens.SUSPEND_KEYWORD, KtTokens.OVERRIDE_KEYWORD, KtTokens.ACTUAL_KEYWORD)

// The shipped configuration ignores composables. Match them the same way when the option is not set at all, so
// that an import alias of `Composable` is exempt in both cases.
private val DEFAULT_IGNORED_ANNOTATIONS = AnnotationPatterns(listOf("Composable"))

// `suspend` stands before the function type that it belongs to: on the type reference, or inside the parentheses of a
// nullable type.
private val KtFunctionType.isSuspend: Boolean
    get() = parents
        .takeWhile { it is KtTypeReference || it is KtNullableType }
        .filterIsInstance<KtModifierListOwner>()
        .any { it.hasModifier(KtTokens.SUSPEND_KEYWORD) }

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
