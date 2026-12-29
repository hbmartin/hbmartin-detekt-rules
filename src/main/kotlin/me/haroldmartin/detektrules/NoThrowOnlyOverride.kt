package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * Reports an override whose whole body throws. Code written against the supertype expects the
 * member to work, so such an override moves the failure from compile time to run time. Implement
 * the member, or split the supertype so that classes which cannot support the member do not have to
 * declare it.
 *
 * The rule looks at `override fun` and at the getters and setters of `override` properties. The body
 * is reported when it is a single `throw`, or a single call to a function that returns `Nothing`,
 * such as `error("unsupported")`. It is not reported when the body does anything else, when that
 * call is a safe call such as `handler?.fail()`, when a lambda passed to it returns from the member,
 * when it calls a non-throwing `Nothing` function such as `SharedFlow.collect` or
 * `awaitCancellation()`, when the member is declared to return `Nothing` or overrides one that is,
 * or when it is `TODO()` or throws `NotImplementedError`, which mark unfinished code and are
 * reported by detekt's `NotImplementedDeclaration`.
 *
 * <noncompliant>
 * class ReadOnlyStore : Store {
 *     override fun save(text: String) = throw UnsupportedOperationException("read-only")
 * }
 * </noncompliant>
 *
 * <compliant>
 * class ReadOnlyStore : ReadableStore {
 *     override fun load(): String = text
 * }
 * </compliant>
 */
class NoThrowOnlyOverride(config: Config) :
    Rule(
        config,
        "An override that only throws breaks the contract of the member it overrides, " +
            "so code written against the supertype fails at run time. " +
            "Implement the member, or split the supertype so that it is not required.",
    ),
    RequiresAnalysisApi {
    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        if (onlyThrows(member = function, body = function)) {
            report(
                Finding(
                    entity = Entity.atName(function),
                    message = "Override `${function.name.orEmpty()}` only throws",
                ),
            )
        }
    }

    override fun visitPropertyAccessor(accessor: KtPropertyAccessor) {
        super.visitPropertyAccessor(accessor)
        if (onlyThrows(member = accessor.property, body = accessor)) {
            val kind = if (accessor.isGetter) "getter" else "setter"
            report(
                Finding(
                    entity = Entity.from(accessor),
                    message = "The $kind of override `${accessor.property.name.orEmpty()}` only throws",
                ),
            )
        }
    }

    private fun onlyThrows(member: KtCallableDeclaration, body: KtDeclarationWithBody): Boolean {
        val only = member.takeIf { it.hasModifier(KtTokens.OVERRIDE_KEYWORD) }?.let { soleExpression(body) }
        return only != null && analyzeWithSession(only) {
            isDeliberateThrow(only, body) && !neverReturnsByContract(member)
        }
    }
}

// The one expression that makes up a body: an expression body, or the only statement of a block. For a `return`
// it is the value returned, since the `return` itself says nothing about whether the member works.
private fun soleExpression(declaration: KtDeclarationWithBody): KtExpression? {
    val body = declaration.bodyExpression
    val only = if (body is KtBlockExpression) body.statements.singleOrNull() else body
    val value = if (only is KtReturnExpression) only.returnedExpression else only
    return value?.let(KtPsiUtil::safeDeparenthesize)
}

// A `throw`, or a call to a function that returns `Nothing`. The type of the expression is not enough to go by:
// a `when` whose branches all `return` has type `Nothing` as well, and so does a call to an inline function that
// loops forever while its lambda returns from the member. It is needed all the same: a safe call such as
// `handler?.fail()` has type `Nothing?`, since it is skipped when the receiver is null. `TODO()` and
// `NotImplementedError` mark unfinished code, which is another rule's subject, and functions such as
// `SharedFlow.collect` or `awaitCancellation()` suspend rather than throw.
private fun KaSession.isDeliberateThrow(expression: KtExpression, body: KtDeclarationWithBody): Boolean {
    val thrown = (expression as? KtThrowExpression)?.thrownExpression?.expressionType?.fqNameString
    val called = expression.takeIf { it !is KtThrowExpression }?.let { resolvedCallableOf(it) } as? KaFunctionSymbol
    val isUnfinished = thrown == NOT_IMPLEMENTED_ERROR_FQ_NAME || called?.fqNameString == TODO_FQ_NAME
    val isNonThrowing = called != null && matchesOrOverrides(called, NON_THROWING_NOTHING_FQ_NAMES)
    val isExempt = isUnfinished || isNonThrowing || returnsFromBody(expression, body)
    val isNothingCall = called?.run { returnType.isNothingType && !returnType.isMarkedNullable } == true &&
        expression.expressionType?.run { isNothingType && !isMarkedNullable } == true
    return !isExempt && (expression is KtThrowExpression || isNothingCall)
}

// Only a return that targets the override itself can make the override complete normally; a labeled
// `return@buildString` or an anonymous-function return inside a thrown message expression does not.
@OptIn(KaExperimentalApi::class)
private fun KaSession.returnsFromBody(expression: KtExpression, body: KtDeclarationWithBody): Boolean {
    val target = body.symbol
    return expression.collectDescendantsOfType<KtReturnExpression>().any { it.resolveSymbol() == target }
}

// Whether the member promises never to return, by its own written type or through a member it overrides (including a
// generic supertype instantiated with `Nothing`, such as `Box<Nothing>`).
@OptIn(KaExperimentalApi::class)
private fun KaSession.neverReturnsByContract(member: KtCallableDeclaration): Boolean {
    val isDeclaredNothing = member.typeReference?.run { type.isNothingType && !type.isMarkedNullable } == true
    val symbol = member.symbol as? KaCallableSymbol
    val owner = symbol?.containingDeclaration as? KaClassSymbol
    return isDeclaredNothing || symbol?.allOverriddenSymbols.orEmpty().any { overridden ->
        val superOwner = overridden.containingDeclaration as? KaClassSymbol
        val returnType = if (owner != null && superOwner != null) {
            createInheritanceTypeSubstitutor(subClass = owner, superClass = superOwner)
                ?.substitute(overridden.returnType)
                ?: overridden.returnType
        } else {
            overridden.returnType
        }
        returnType.isNothingType && !returnType.isMarkedNullable
    }
}

private const val TODO_FQ_NAME = "kotlin.TODO"

private const val NOT_IMPLEMENTED_ERROR_FQ_NAME = "kotlin.NotImplementedError"

private val NON_THROWING_NOTHING_FQ_NAMES = setOf(
    "kotlinx.coroutines.flow.SharedFlow.collect",
    "kotlinx.coroutines.awaitCancellation",
    "kotlin.system.exitProcess",
)
