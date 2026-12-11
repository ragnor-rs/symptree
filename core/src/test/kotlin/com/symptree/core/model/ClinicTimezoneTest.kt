package com.symptree.core.model

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** [Clinic.timezone] is the one reader of `config.preferences.timezone`. */
class ClinicTimezoneTest {

    private fun clinic(config: JsonObject) = Clinic(
        id = 1,
        slug = "clinic-tz",
        name = "TZ",
        defaultLanguage = "ru",
        allowedLanguages = listOf("ru"),
        config = config,
        isActive = true,
    )

    private fun withTimezone(value: JsonElement) =
        clinic(buildJsonObject { put("preferences", buildJsonObject { put("timezone", value) }) })

    @Test
    fun `a set zone id is returned as stored`() {
        assertEquals("Asia/Almaty", withTimezone(JsonPrimitive("Asia/Almaty")).timezone)
    }

    @Test
    fun `absent preferences or timezone is UTC`() {
        assertEquals("UTC", clinic(JsonObject(emptyMap())).timezone)
        assertEquals("UTC", clinic(buildJsonObject { put("preferences", JsonObject(emptyMap())) }).timezone)
    }

    @Test
    fun `blank and non-string values are UTC, never passed through`() {
        assertEquals("UTC", withTimezone(JsonPrimitive("  ")).timezone)
        assertEquals("UTC", withTimezone(JsonPrimitive(5)).timezone)
        assertEquals("UTC", withTimezone(JsonPrimitive(true)).timezone)
        assertEquals("UTC", withTimezone(JsonObject(emptyMap())).timezone)
        assertEquals("UTC", clinic(buildJsonObject { put("preferences", JsonPrimitive("x")) }).timezone)
    }
}
