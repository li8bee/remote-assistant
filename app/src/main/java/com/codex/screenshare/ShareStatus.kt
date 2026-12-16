package com.codex.screenshare

import androidx.annotation.StringRes

/** UI text comes only from resources. Network details and exception messages stay in DebugLog. */
internal enum class ShareStatus(@StringRes val label: Int, val active: Boolean = false, val error: Boolean = false) {
    READY(R.string.ready),
    CONSENT(R.string.consent),
    CONNECTING(R.string.connecting, active = true),
    RETRYING(R.string.retrying, active = true),
    REFRESHING(R.string.refreshing, active = true),
    SHARING(R.string.sharing, active = true),
    CONTROLLING(R.string.control_sharing, active = true),
    RECONNECTING(R.string.reconnecting, active = true),
    STOPPING(R.string.stopping, active = true),
    STOPPED(R.string.stopped),
    CANCELLED(R.string.cancelled),
    VPN_DENIED(R.string.vpn_denied, error = true),
    NO_SUBSCRIPTION(R.string.no_subscription, error = true),
    SUBSCRIPTION_UNAVAILABLE(R.string.subscription_unavailable, error = true),
    VPN_LIMIT(R.string.vpn_limit, error = true),
    VPN_UNAVAILABLE(R.string.vpn_unavailable, error = true),
    NO_INTERNET(R.string.no_internet, error = true),
    NO_SERVER(R.string.no_server, error = true),
    SERVER_DENIED(R.string.server_denied, error = true),
    CAPTURE_FAILED(R.string.capture_failed, error = true),
    NEW_CONSENT(R.string.new_consent, error = true),
    CONTROL_UNAVAILABLE(R.string.control_not_ready, error = true),
    START_FAILED(R.string.start_failed, error = true);

    val sharing get() = this == SHARING || this == CONTROLLING || this == RECONNECTING
    val enabled get() = this != CONSENT && this != STOPPING

    @get:StringRes
    val action: Int get() = when {
        sharing || this == STOPPING -> R.string.share_stop
        active -> R.string.share_cancel
        else -> R.string.share_start
    }

    companion object {
        fun failure(error: Throwable, stage: ShareStatus): ShareStatus = when (error) {
            is ShareProblem -> error.status ?: stage
            is SessionApi.Failure -> if (error.status == 401 || error.status == 403) SERVER_DENIED else NO_SERVER
            else -> stage
        }
    }
}

internal class ShareProblem(val description: String, val status: ShareStatus? = null) : Exception()
