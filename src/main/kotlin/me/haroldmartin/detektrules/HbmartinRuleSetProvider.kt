package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.RuleSet
import io.gitlab.arturbosch.detekt.api.RuleSetProvider

/**
 * Provides Hbmartin's rule set: a somewhat opinionated set of rules primarily intended to avoid
 * crashes and bugs related to mutability and nullability. Its default configuration is shipped in
 * `config/config.yml`.
 */
class HbmartinRuleSetProvider : RuleSetProvider {
    override val ruleSetId: String = "HbmartinRuleSet"

    override fun instance(config: Config): RuleSet {
        return RuleSet(
            ruleSetId,
            listOf(
                AvoidFirstOrLastOnList(config),
                AvoidGlobalScope(config),
                AvoidMutableCollections(config),
                AvoidToIntOrThrowingConversions(config),
                AvoidVarsExceptWithDelegate(config),
                DontForceCast(config),
                MutableTypeShouldBePrivate(config),
                NoCallbacksInFunctions(config),
                NoDeferredResultInPublicApi(config),
                NoLateinitVar(config),
                NoNotNullOperator(config),
                NoRunBlocking(config),
                NoUncheckedIndexing(config),
                NoVarsInConstructor(config),
                WhenBranchSingleLineOrBraces(config),
            ),
        )
    }
}
