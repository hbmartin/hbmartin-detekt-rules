package me.haroldmartin.detektrules

import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider

internal const val HBMARTIN_RULE_SET_ID = "HbmartinRuleSet"

/**
 * Provides Hbmartin's rule set: a somewhat opinionated set of rules primarily intended to avoid
 * crashes and bugs related to mutability and nullability. Its default configuration is shipped in
 * `config/config.yml`.
 */
class HbmartinRuleSetProvider : RuleSetProvider {
    override val ruleSetId: RuleSetId = RuleSetId(HBMARTIN_RULE_SET_ID)

    override fun instance(): RuleSet = RuleSet(
        ruleSetId,
        listOf(
            ::AvoidEnumValueOf,
            ::AvoidFirstOrLastOnList,
            ::AvoidGlobalScope,
            ::AvoidMapGetValue,
            ::AvoidMutableCollections,
            ::AvoidToIntOrThrowingConversions,
            ::AvoidVarsExceptWithDelegate,
            ::DontForceCast,
            ::MutableTypeShouldBePrivate,
            ::NoActivityContextInCallbackFlow,
            ::NoCallableReferenceToJavaClass,
            ::NoCallbacksInFunctions,
            ::NoClickableAfterClearSemantics,
            ::NoDeferredResultInPublicApi,
            ::NoDuplicateKeysInMapOf,
            ::NoImplicitOffsetForLocalDateTime,
            ::NoInactiveRuleSuppression,
            ::NoLateinitVar,
            ::NoMissingRememberKeys,
            ::NoNotNullOperator,
            ::NoRunBlocking,
            ::NoThrowOnlyOverride,
            ::NoUncheckedIndexing,
            ::NoUnobservedMutableStateFlow,
            ::NoUnownedCoroutineScope,
            ::NoVarsInConstructor,
            ::WhenBranchSingleLineOrBraces,
        ),
    )
}
