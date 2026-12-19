package com.v2ray.ang.ui.mobile

import com.v2ray.ang.R
import com.v2ray.ang.handler.RuleSubscriptionError

fun RuleSubscriptionError.messageRes(): Int = when (this) {
    RuleSubscriptionError.NOT_FOUND -> R.string.rule_subscription_error_not_found
    RuleSubscriptionError.INVALID_NAME -> R.string.rule_subscription_error_name
    RuleSubscriptionError.INVALID_URL -> R.string.rule_subscription_error_url
    RuleSubscriptionError.OUTBOUND_MISSING -> R.string.rule_subscription_error_outbound
    RuleSubscriptionError.FETCH_FAILED -> R.string.rule_subscription_error_fetch
    RuleSubscriptionError.EMPTY_RULES -> R.string.rule_subscription_error_empty
    RuleSubscriptionError.STORAGE_FAILED -> R.string.rule_subscription_error_storage
}
