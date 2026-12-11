package com.symptree.core.push

import com.symptree.core.scheduler.ReminderKind

/** The push service a device token belongs to; the wire value is [wire]. */
enum class PushProvider {
    FCM,
    APNS,
    ;

    /** The DB / API token (`fcm`, `apns`). */
    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String): PushProvider? = entries.firstOrNull { it.wire == value }
    }
}

/** One device a push is addressed to: the provider, the build's app id and the registration token. */
data class DeviceToken(
    val provider: PushProvider,
    val appId: String,
    val token: String,
)

/**
 * AC-TT7WZ2.8 (issue #21) — everything a reminder push carries: the semantic
 * reminder [kind] and the [bookingId], and nothing else. No name, phone,
 * complaint, conclusion, doctor or time is in it; the app picks its own wording
 * for the kind and fetches the booking's details over TLS when the patient opens
 * the notification. A transport builds its envelope from this type alone, so it
 * has nothing else to leak.
 */
data class PushPayload(
    val kind: ReminderKind,
    val bookingId: Long,
) {
    /** The app-visible data fields, as every transport sends them. */
    fun data(): Map<String, String> = mapOf(
        "kind" to kind.wire,
        "booking_id" to bookingId.toString(),
    )
}

/** What a provider said about one send. */
enum class PushResult {
    DELIVERED,

    /** The token is dead (uninstalled, expired, wrong app); it is removed and never retried. */
    TOKEN_GONE,
}

/** Sends one [PushPayload] to one device through one provider. Throws on a failure worth retrying. */
interface PushTransport {
    suspend fun send(device: DeviceToken, payload: PushPayload): PushResult
}

/** Thrown for a send the provider refused for a reason other than a dead token. */
class PushSendException(message: String) : RuntimeException(message)
