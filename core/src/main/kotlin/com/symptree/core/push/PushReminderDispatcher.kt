package com.symptree.core.push

import com.symptree.core.db.ClaimedPushReminder
import com.symptree.core.db.DeviceTokenRepo
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("com.symptree.core.push.PushReminderDispatcher")

/**
 * FR-TT7WZ2 (issue #21) — delivers a reminder of a `PATIENT_ACCOUNT` session as a
 * device push: one [PushPayload] (kind + booking id) to every device registered
 * for the session's account, through the [transports] of each device's provider.
 *
 * A reminder whose booking is gone, or whose account has no device (the MCP
 * gateway registers none), reaches nobody. A token its provider reports dead is
 * removed. Any other failure, or a provider with no transport configured, throws
 * after every device has been tried, so the scheduler marks the reminder `failed`.
 */
class PushReminderDispatcher(
    private val devices: DeviceTokenRepo,
    private val transports: Map<PushProvider, PushTransport>,
) {
    suspend fun dispatch(reminder: ClaimedPushReminder) {
        val bookingId = reminder.bookingId ?: return
        val payload = PushPayload(kind = reminder.kind, bookingId = bookingId)
        var failures = 0
        for (device in devices.listForAccount(reminder.clinicId, reminder.accountId)) {
            val transport = transports[device.provider]
            if (transport == null) {
                logger.warn("reminder {}: no {} transport configured", reminder.id, device.provider.wire)
                failures++
                continue
            }
            try {
                if (transport.send(device, payload) == PushResult.TOKEN_GONE) {
                    devices.remove(reminder.clinicId, reminder.accountId, device.provider, device.token)
                }
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                logger.warn("reminder {}: {} send failed: {}", reminder.id, device.provider.wire, e.message)
                failures++
            }
        }
        if (failures > 0) throw PushSendException("reminder ${reminder.id}: $failures device(s) not reached")
    }
}
