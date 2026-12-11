package com.symptree.core.db

import com.symptree.core.Fixtures
import com.symptree.core.crypto.PiiCipher
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.model.IdentityKind
import com.symptree.core.patient.IdentityProofService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Issue #34 — one system patient id per person, holding any number of external
 * identities; a further identity joins only once the person shows they control
 * it; a clinic reads only what the patient did at that clinic.
 */
class GlobalPatientIT {

    private val db = PostgresTestSupport.database()
    private lateinit var sessions: SessionRepo
    private lateinit var patients: PatientRepo
    private lateinit var proofs: IdentityProofRepo
    private val cipher = PiiCipher("0123456789abcdef0123456789abcdef".toByteArray())
    private var clinicA = 0L
    private var clinicB = 0L

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        sessions = SessionRepo(db)
        patients = PatientRepo(db)
        proofs = IdentityProofRepo(db)
        val clinics = ClinicRepo(db)
        clinicA = Fixtures.fixtureClinic(clinics, slug = "gp-a").clinic.id
        clinicB = Fixtures.fixtureClinic(clinics, slug = "gp-b").clinic.id
    }

    private fun service(clock: Clock = Clock.systemUTC()) = IdentityProofService(proofs, cipher, clock)

    private fun patientOf(sessionId: Long): Long = assertNotNull(sessions.findById(sessionId)?.patientId)

    // --- First contact and the same patient later ---

    @Test
    fun `a first contact creates a patient with that one identity`() {
        val session = sessions.insertActive(clinicA, "TELEGRAM", "tg-first", "ru")

        val patient = patientOf(session)
        assertEquals(listOf(ExternalIdentity(IdentityKind.TELEGRAM, "tg-first")), patients.identitiesOf(patient))
    }

    @Test
    fun `a later contact through the same identity, at any clinic, is the same patient`() {
        val first = sessions.insertActive(clinicA, "TELEGRAM", "tg-same", "ru")
        sessions.cancelActive(first)
        val again = sessions.insertActive(clinicA, "TELEGRAM", "tg-same", "kk")
        val elsewhere = sessions.insertActive(clinicB, "TELEGRAM", "tg-same", "ru")

        assertEquals(patientOf(first), patientOf(again))
        assertEquals(patientOf(first), patientOf(elsewhere))
        assertEquals(1, patients.identitiesOf(patientOf(first)).size)
    }

    @Test
    fun `different identities are different patients until proven otherwise`() {
        val telegram = sessions.insertActive(clinicA, "TELEGRAM", "42", "ru")
        val whatsapp = sessions.insertActive(clinicA, "WHATSAPP", "42", "ru")

        assertNotEquals(patientOf(telegram), patientOf(whatsapp))
    }

    @Test
    fun `a new patient account is a first contact of its own`() {
        val account = PatientAccountRepo(db).createAccount(clinicA)

        val patient = assertNotNull(
            patients.findPatientId(ExternalIdentity(IdentityKind.PATIENT_ACCOUNT, account.toString())),
        )
        val session = sessions.insertActive(clinicA, "PATIENT_ACCOUNT", account.toString(), "ru")
        assertEquals(patient, patientOf(session))
    }

    @Test
    fun `sessions and bookings are read by patient id whichever channel made them`() {
        val telegram = sessions.insertActive(clinicA, "TELEGRAM", "tg-ch", "ru")
        val patient = patientOf(telegram)
        val issued = service().challenge(ExternalIdentity(IdentityKind.TELEGRAM, "tg-ch"))
        val account = PatientAccountRepo(db)
            .createAccountFor(clinicA, assertNotNull(service().verify(issued.proofId, issued.code)))
        val viaApp = sessions.insertActive(clinicA, "PATIENT_ACCOUNT", account.toString(), "ru")
        val booking = insertBooking(clinicA, viaApp)

        assertEquals(patient, patientOf(viaApp))
        assertEquals(listOf(telegram, viaApp), sessions.listForPatient(clinicA, patient).map { it.id })
        assertEquals(listOf(booking), BookingRepo(db).listForPatient(clinicA, patient).map { it.id })
    }

    @Test
    fun `an account made for an identity nobody holds yet starts a patient holding both`() {
        val email = service().identity(IdentityKind.EMAIL, "new@example.com")
        val issued = service().challenge(email)

        val account = PatientAccountRepo(db)
            .createAccountFor(clinicA, assertNotNull(service().verify(issued.proofId, issued.code)))

        val patient = assertNotNull(patients.findPatientId(email))
        assertEquals(
            patient,
            patients.findPatientId(ExternalIdentity(IdentityKind.PATIENT_ACCOUNT, account.toString())),
        )
    }

    // --- Identities ---

    @Test
    fun `a patient holds identities of every kind, and one identity belongs to at most one patient`() {
        val patient = patientOf(sessions.insertActive(clinicA, "TELEGRAM", "tg-many", "ru"))
        for (identity in listOf(
            service().identity(IdentityKind.WHATSAPP, "+77010000000"),
            service().identity(IdentityKind.EMAIL, "Person@Example.com"),
            service().identity(IdentityKind.PATIENT_ACCOUNT, "9001"),
        )) {
            val issued = service().challenge(identity)
            assertEquals(
                AddIdentityResult.ADDED,
                patients.addIdentity(patient, assertNotNull(service().verify(issued.proofId, issued.code))),
            )
        }

        assertEquals(
            listOf(IdentityKind.TELEGRAM, IdentityKind.WHATSAPP, IdentityKind.EMAIL, IdentityKind.PATIENT_ACCOUNT),
            patients.identitiesOf(patient).map { it.kind },
        )
        val other = patientOf(sessions.insertActive(clinicA, "TELEGRAM", "tg-other", "ru"))
        assertThrows<SQLException> {
            db.getConnection().use { conn ->
                conn.prepareStatement(
                    "INSERT INTO patient_identities (patient_id, kind, value) VALUES (?, 'TELEGRAM', 'tg-many')",
                ).use { ps ->
                    ps.setLong(1, other)
                    ps.executeUpdate()
                }
            }
        }
    }

    @Test
    fun `an email identity is stored as a keyed digest of the normalised address`() {
        val identity = service().identity(IdentityKind.EMAIL, "  Person@Example.COM ")

        assertEquals(service().identity(IdentityKind.EMAIL, "person@example.com"), identity)
        assertFalse(identity.value.contains("example", ignoreCase = true))
        assertEquals(cipher.blindIndex("person@example.com"), identity.value)
    }

    // --- Proof of control ---

    @Test
    fun `a shown claim adds the identity to the patient`() {
        val patient = patientOf(sessions.insertActive(clinicA, "TELEGRAM", "tg-claim", "ru"))
        val email = service().identity(IdentityKind.EMAIL, "me@example.com")

        val issued = service().challenge(email)
        val proven = assertNotNull(service().verify(issued.proofId, issued.code))

        assertEquals(AddIdentityResult.ADDED, patients.addIdentity(patient, proven))
        assertEquals(patient, patients.findPatientId(email))
        assertEquals(AddIdentityResult.ALREADY_THIS_PATIENTS, patients.addIdentity(patient, proven))
    }

    @Test
    fun `a wrong code proves nothing`() {
        val issued = service().challenge(service().identity(IdentityKind.EMAIL, "me@example.com"))

        assertNull(service().verify(issued.proofId, wrong(issued.code)))
        assertNull(service().verify(issued.proofId + 1, issued.code))
    }

    @Test
    fun `a challenge is spent by its first success`() {
        val issued = service().challenge(service().identity(IdentityKind.EMAIL, "me@example.com"))

        assertNotNull(service().verify(issued.proofId, issued.code))
        assertNull(service().verify(issued.proofId, issued.code))
    }

    @Test
    fun `an expired challenge proves nothing`() {
        val issuedAt = Instant.parse("2027-01-01T10:00:00Z")
        val issued = service(Clock.fixed(issuedAt, ZoneOffset.UTC))
            .challenge(service().identity(IdentityKind.EMAIL, "me@example.com"))

        val late = Clock.fixed(issuedAt.plus(IdentityProofService.DEFAULT_TTL).plus(Duration.ofSeconds(1)), ZoneOffset.UTC)
        assertNull(service(late).verify(issued.proofId, issued.code))
    }

    @Test
    fun `too many wrong codes spend the challenge even for the right one`() {
        val issued = service().challenge(service().identity(IdentityKind.EMAIL, "me@example.com"))
        repeat(IdentityProofService.DEFAULT_MAX_ATTEMPTS) {
            assertNull(service().verify(issued.proofId, wrong(issued.code)))
        }

        assertNull(service().verify(issued.proofId, issued.code))
    }

    @Test
    fun `a shown claim on an identity another patient holds adds nothing and moves nothing`() {
        val holder = patientOf(sessions.insertActive(clinicA, "TELEGRAM", "tg-held", "ru"))
        val claimant = patientOf(sessions.insertActive(clinicA, "WHATSAPP", "wa-claimant", "ru"))
        val held = ExternalIdentity(IdentityKind.TELEGRAM, "tg-held")

        val issued = service().challenge(held)
        val proven = assertNotNull(service().verify(issued.proofId, issued.code))

        assertEquals(AddIdentityResult.HELD_BY_ANOTHER_PATIENT, patients.addIdentity(claimant, proven))
        assertEquals(holder, patients.findPatientId(held))
        assertEquals(listOf(IdentityKind.WHATSAPP), patients.identitiesOf(claimant).map { it.kind })
    }

    // --- Clinic isolation ---

    @Test
    fun `a clinic reads only what the patient did at that clinic, and nothing changes for it when they use another`() {
        val atA = sessions.insertActive(clinicA, "TELEGRAM", "tg-two", "ru")
        val patient = patientOf(atA)
        val bookingA = insertBooking(clinicA, atA)
        val beforeList = sessions.listForClinic(clinicA)
        val beforeDetail = sessions.findByIdForClinic(clinicA, atA)
        val beforeBookings = BookingRepo(db).listForClinic(clinicA)

        val atB = sessions.insertActive(clinicB, "TELEGRAM", "tg-two", "ru")
        insertBooking(clinicB, atB)

        assertEquals(patient, patientOf(atB))
        assertEquals(listOf(atA), sessions.listForPatient(clinicA, patient).map { it.id })
        assertEquals(listOf(bookingA), BookingRepo(db).listForPatient(clinicA, patient).map { it.id })
        assertNull(sessions.findByIdForClinic(clinicA, atB))
        assertFalse(sessions.existsForClinic(clinicA, atB))
        assertEquals(beforeList, sessions.listForClinic(clinicA))
        assertEquals(beforeDetail, sessions.findByIdForClinic(clinicA, atA))
        assertEquals(beforeBookings, BookingRepo(db).listForClinic(clinicA))
    }

    @Test
    fun `an anonymized session is detached from its patient`() {
        val session = sessions.insertActive(clinicA, "TELEGRAM", "tg-erase", "ru")
        val patient = patientOf(session)

        assertEquals(1, sessions.anonymize(clinicA, session))

        assertNull(sessions.findById(session)?.patientId)
        assertTrue(sessions.listForPatient(clinicA, patient).isEmpty())
    }

    private fun wrong(code: String): String = code.map { if (it == '9') '0' else it + 1 }.joinToString("")

    private fun insertBooking(clinicId: Long, sessionId: Long): Long =
        db.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO bookings (clinic_id, session_id, source_id, external_doctor_id, specialist_code, " +
                    "slot_at, slot_end) VALUES (?, ?, 'internal', ?, 'therapist', " +
                    "'2027-01-10T09:00:00Z'::timestamptz, '2027-01-10T09:30:00Z'::timestamptz) RETURNING id",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, sessionId)
                ps.setString(3, "doc-$clinicId-$sessionId")
                ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
        }
}
