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
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.isExtensionDeclaration

/**
 * Reports function-type (callback) parameters in functions. Callbacks mix concurrency paradigms
 * and are likely to lead to bugs or stalled threads, prefer suspend functions instead. Receiver
 * lambdas, extension functions, and inline functions can be permitted with the `allowReceivers`,
 * `allowExtensions`, and `allowInline` options, and `ignoreAnnotated: ['Composable']` permits
 * callbacks in composables.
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
        function
            .functionTypeParameters
            ?.mapNotNull { paramText ->
                if (paramText.contains(".(") && allowReceivers) {
                    null
                } else {
                    paramText
                }
            }
            ?.takeIf { it.isNotEmpty() }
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
}

@Suppress("AvoidMutableCollections")
private val KtNamedFunction.functionTypeParameters: List<String>?
    get() = valueParameterList?.run { parameters.flatMap { it.functionTypeParameters } }

private val KtParameter.functionTypeParameters: List<String>
    get() = typeReference?.run { children.mapNotNull { if (it is KtFunctionType) this.text else null } }.orEmpty()
