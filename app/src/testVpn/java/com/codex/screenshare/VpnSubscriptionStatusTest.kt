package com.codex.screenshare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VpnSubscriptionStatusTest {
    @Test fun blankSubscriptionIsReportedAsMissing() {
        val missing = assertThrows(ShareProblem::class.java) { VpnSubscription.validate(" ") }
        assertEquals(ShareStatus.NO_SUBSCRIPTION, ShareStatus.failure(missing, ShareStatus.SUBSCRIPTION_UNAVAILABLE))
    }
}
