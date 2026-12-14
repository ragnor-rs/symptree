package com.symptree.core.db

import java.time.Instant

/**
 * A [ConsentLedger] in which everyone has given consent everywhere. Stands at
 * `SessionService`'s `consents` seam in tests about what happens once consent is
 * in force, so each of them does not have to walk the consent turn first. Tests
 * about consent itself use the real [ConsentRepo].
 */
object GrantedConsents : ConsentLedger {
    private val granted = ConsentDecision(granted = true, decidedAt = Instant.EPOCH)

    override fun latest(clinicId: Long, patientId: Long): ConsentDecision = granted

    override fun latestForIdentity(clinicId: Long, kind: String, value: String): ConsentDecision = granted

    override fun record(clinicId: Long, patientId: Long, granted: Boolean): ConsentDecision =
        ConsentDecision(granted = granted, decidedAt = Instant.EPOCH)
}
