package com.symptree.core.push

import com.symptree.core.scheduler.ReminderKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * AC-TT7WZ2.8, issue #21 — a push payload carries no PII: no complaint,
 * conclusion, name or phone field, in the payload type or in what either
 * provider is sent. It carries the reminder kind and the booking id, nothing else.
 */
class PushPayloadNoPiiTest {

    private val forbidden = listOf("complaint", "conclusion", "name", "phone")

    private val payload = PushPayload(kind = ReminderKind.PRE_VISIT_24H, bookingId = 4711L)
    private val device = DeviceToken(PushProvider.FCM, "kz.clinic.app", "device-token-1")

    /** Every object key anywhere in [element], depth-first. */
    private fun keysOf(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.flatMap { (key, value) -> listOf(key) + keysOf(value) }
        is JsonArray -> element.flatMap(::keysOf)
        is JsonPrimitive -> emptyList()
    }

    private fun assertNoPiiKeys(element: JsonElement, sentTo: String) {
        for (key in keysOf(element)) {
            val hit = forbidden.firstOrNull { key.contains(it, ignoreCase = true) }
            assertTrue(hit == null, "$sentTo payload carries a `$key` field: $element")
        }
    }

    @Test
    fun `the payload type holds the kind and the booking id and nothing else`() {
        val fields = PushPayload::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(setOf("kind", "bookingId"), fields)
        assertEquals(mapOf("kind" to "pre_visit_24h", "booking_id" to "4711"), payload.data())
    }

    @Test
    fun `the FCM message carries no complaint, conclusion, name or phone field`() {
        val message = FcmTransport.message(device, payload)
        assertNoPiiKeys(message, "FCM")
        assertEquals(JsonObject(payload.data().mapValues { JsonPrimitive(it.value) }), message["data"])
    }

    @Test
    fun `the APNs body carries no complaint, conclusion, name or phone field`() {
        val body = ApnsTransport.body(payload)
        assertNoPiiKeys(body, "APNs")
        assertEquals(setOf("aps", "kind", "booking_id"), body.keys)
    }
}
