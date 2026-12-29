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
import org.jetbrains.kotlin.psi.KtTypeElement
import org.jetbrains.kotlin.psi.psiUtil.isExtensionDeclaration

/**
 * Reports function-type (callback) parameters in functions, including nullable ones such as
 * `onDone: (() -> Unit)? = null`. Callbacks mix concurrency paradigms
 * and are likely to lead to bugs or stalled threads, prefer suspend functions instead. Receiver
 * lambdas, extension functions, and inline functions can be permitted with the `allowReceivers`,
 * `allowExtensions`, and `allowInline` options, and `ignoreAnnotated: ['Composable']` permits
 * callbacks in composables.
 *
 * <noncompliant>
 * fun fetchThing(callback: (Thing) -> Unit) { }
 * fun fetchOther(callback: ((Thing) -> Unit)? = null) { }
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
        val callbacks = function.valueParameters.mapNotNull { parameter ->
            val functionType = parameter.typeReference?.typeElement.functionType()
            val isAllowedReceiver = allowReceivers && functionType?.receiverTypeReference != null
            parameter.typeReference?.text?.takeIf { functionType != null && !isAllowedReceiver }
        }
        if (callbacks.isNotEmpty()) {
            report(
                Finding(
                    entity = Entity.from(function),
                    message = "${function.name ?: "Function"} should not have callbacks: " +
                        callbacks.joinToString(),
                ),
            )
        }
    }
}

// A typealias for a function type is not seen through, since that needs type resolution.
private tailrec fun KtTypeElement?.functionType(): KtFunctionType? = when (this) {
    is KtNullableType -> innerType.functionType()
    is KtFunctionType -> this
    else -> null
}
