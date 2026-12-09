package com.symptree.core.source

/**
 * Source-agnostic reference to the patient a [BookingProvider] is booking for.
 *
 * [sessionId] is symptree's own session the booking is made in. The internal
 * source binds the booking row to exactly that session; an external source
 * ignores it. An id alone cannot name the session: the same [externalId] string
 * can belong to a messenger user and to a patient account in one clinic.
 */
data class PatientRef(
    val externalId: String?,
    val displayName: String?,
    val phone: String?,
    val languageCode: String,
    val sessionId: Long? = null,
)
