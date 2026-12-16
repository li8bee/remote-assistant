package com.codex.screenshare

import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException

class ShareStatusTest {
    @Test fun connectingCanBeCancelledAndOnlySharingShowsStop() {
        assertEquals(R.string.share_start, ShareStatus.READY.action)
        assertEquals(R.string.share_cancel, ShareStatus.CONNECTING.action)
        assertEquals(R.string.share_cancel, ShareStatus.REFRESHING.action)
        assertEquals(R.string.share_stop, ShareStatus.SHARING.action)
        assertEquals(R.string.share_stop, ShareStatus.RECONNECTING.action)
        assertFalse(ShareStatus.STOPPING.enabled)
        assertFalse(ShareStatus.CONSENT.enabled)
        ShareStatus.entries.filter { it.error }.forEach {
            assertTrue(it.enabled)
            assertFalse(it.active)
            assertEquals(R.string.share_start, it.action)
        }
    }

    @Test fun distinguishesProviderAndServerFailuresWithoutDisplayingTechnicalDetails() {
        val error = ConnectException("private address")
        assertEquals(ShareStatus.SUBSCRIPTION_UNAVAILABLE, ShareStatus.failure(error, ShareStatus.SUBSCRIPTION_UNAVAILABLE))
        assertEquals(ShareStatus.NO_SERVER, ShareStatus.failure(error, ShareStatus.NO_SERVER))
        assertEquals(ShareStatus.SERVER_DENIED, ShareStatus.failure(SessionApi.Failure(403), ShareStatus.NO_SERVER))
        assertEquals(ShareStatus.NO_SERVER, ShareStatus.failure(SessionApi.Failure(502), ShareStatus.NO_SERVER))
        val unavailable = VpnProblem("HTTPS /api/health", ShareStatus.NO_SERVER)
        assertEquals(ShareStatus.NO_SERVER, ShareStatus.failure(unavailable, ShareStatus.VPN_UNAVAILABLE))
        val missing = assertThrows(VpnProblem::class.java) { VpnSubscription.validate(" ") }
        assertEquals(ShareStatus.NO_SUBSCRIPTION, ShareStatus.failure(missing, ShareStatus.SUBSCRIPTION_UNAVAILABLE))
    }
}
