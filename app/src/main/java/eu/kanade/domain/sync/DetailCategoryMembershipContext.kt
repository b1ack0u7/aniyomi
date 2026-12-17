package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.CategoryMembershipDecision
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack

fun detailCategoryMembershipContext(
    stack: Stack,
    identity: SecondaryContentIdentity,
    private: Boolean,
    observedParent: ContentSession?,
    privateNow: () -> Boolean = { private },
    current: () -> Boolean,
): CategoryMembershipDecision = CategoryMembershipDecision(
    stack,
    identity,
    private,
    targetCurrent = { observedParent?.matchesMembershipTarget(it) == true },
) {
    observedParent?.isCurrentContext == true &&
        current() &&
        privateNow() == private &&
        current() &&
        privateNow() == private &&
        observedParent.isCurrentContext &&
        current()
}

fun leaveDetailForCategoryEditor(
    decision: CategoryMembershipDecision,
    globalPrivateNow: () -> Boolean,
    clearMemberships: () -> Unit,
    onBlocked: () -> Unit,
): Boolean {
    val current = decision.isCurrent
    globalPrivateNow()
    val allowed = current && decision.isCurrent
    decision.close()
    if (!allowed) {
        onBlocked()
        return false
    }
    clearMemberships()
    return true
}
