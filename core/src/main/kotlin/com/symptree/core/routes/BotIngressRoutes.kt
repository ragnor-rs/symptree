package com.symptree.core.routes

import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.PatientIdentity
import com.symptree.core.llm.LlmRejectedException
import com.symptree.core.symptomizer.ConclusionNode
import com.symptree.core.symptomizer.LanguageNotAllowedException
import com.symptree.core.symptomizer.PromptOption
import com.symptree.core.symptomizer.SessionService
import com.symptree.core.symptomizer.StepResult
import com.symptree.core.model.Clinic
import com.symptree.core.model.Platform
import com.symptree.core.model.timezone
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
private data class BotIngressErrorResponse(val error: String, val detail: String? = null)

private const val BOT_INGRESS_SECRET_HEADER = "X-API-Key"

private const val BEARER_PREFIX = "Bearer "

/** Callback payload prefix of a [IngressOutcomeDto.TreePicker] option: `tree:<algorithm id>`. */
private const val TREE_CALLBACK_PREFIX = "tree:"

/** The command that asks for consent again, and the callback prefix of its two replies (issue #12). */
private const val CONSENT_COMMAND = "/consent"
private const val CONSENT_CALLBACK_PREFIX = "consent:"
private const val CONSENT_GIVE = "consent:give"
private const val CONSENT_REFUSE = "consent:refuse"

/** The clinic's enabled goals offered on the welcome menu (M2: a fixed set). */
private val WELCOME_GOALS = listOf(
    GoalKey.SYMPTOM_CONSULTATION,
    GoalKey.APPOINTMENT_BOOKING,
    GoalKey.SERVICE_INFO,
)

/**
 * AC-W3WDWH.2 / FR-VWRNDR — mounts `POST /api/v1/clinics/{slug}/bot/ingress`.
 *
 * Contract (FR-VWRNDR): the response is a [IngressResponseDto] carrying the
 * resolved session language plus a list of **semantic outcome DTOs**. `core`
 * emits *what happened* as typed, data-holding fields and localizes only its own
 * algorithm-tree text; the `messaging` frontend owns every view concern (chrome
 * strings, icons, datetime formatting, layout). No localization key, catalog
 * key, or finished chrome string crosses this wire.
 *
 *  - Auth: shared-secret via the `X-API-Key` header. Missing/wrong → 401.
 *  - `user.platform` must be a [Platform] value (else 400 `unknown_platform`).
 *    `PATIENT_ACCOUNT` also needs a live patient token for this clinic and this
 *    account (see [patientAuthorized]).
 *  - Consent (issue #12): until the patient has consent in force at this clinic,
 *    every turn except a language switch answers [IngressOutcomeDto.ConsentRequest],
 *    and what the turn carried is neither stored nor sent to the LLM. A language
 *    switch is followed by the request in the new language. `consent:give`
 *    records consent and shows the welcome menu; `consent:refuse` records the
 *    refusal, ends the session and answers [IngressOutcomeDto.ConsentRefused].
 *    `/consent` asks again at any time, so a patient can confirm or withdraw.
 *  - `/start` or empty payload → [IngressOutcomeDto.Welcome].
 *  - `callbackData = "goal:<id>"` → [IngressOutcomeDto.GoalPrompt].
 *  - `callbackData = "tree:<id>"` before a tree is picked → starts that tree's
 *    walk via `SessionService.pickAlgorithm` (AC-TXXAZG.2).
 *  - Any other text → drives `SessionService.applyStep` and maps its
 *    [StepResult] to one semantic [IngressOutcomeDto].
 *
 * State mutation stays in `SessionService`; this layer is pure translation + I/O.
 */
fun Route.botIngressRoutes(
    clinicRepo: ClinicRepo,
    sessionService: SessionService,
    botIngressSharedSecret: String,
    resolvePatient: (String) -> PatientIdentity? = { null },
) {
    route("/api/v1/clinics/{slug}/bot/ingress") {
        post {
            val presented = call.request.headers[BOT_INGRESS_SECRET_HEADER]
            if (presented.isNullOrBlank() || presented != botIngressSharedSecret) {
                call.respond(HttpStatusCode.Unauthorized, BotIngressErrorResponse("unauthorized"))
                return@post
            }

            val slug = call.parameters["slug"].orEmpty()
            val request = try {
                call.receive<IngressRequest>()
            } catch (e: Exception) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    BotIngressErrorResponse("invalid_body", detail = e.message),
                )
                return@post
            }

            val clinic = clinicRepo.findBySlug(slug)
            if (clinic == null) {
                call.respond(HttpStatusCode.NotFound, BotIngressErrorResponse("clinic_not_found"))
                return@post
            }

            val platform = Platform.fromWire(request.user.platform)
            if (platform == null) {
                call.respond(HttpStatusCode.BadRequest, BotIngressErrorResponse("unknown_platform"))
                return@post
            }
            if (platform == Platform.PATIENT_ACCOUNT &&
                !call.patientAuthorized(request.user.id, clinic, resolvePatient)
            ) {
                return@post
            }

            // AC-W3WDWH.10 — post-conclusion behavior: if the user's last
            // session is `concluded` and they have no active session, treat
            // free-text or a fresh callback as a return-to-start (welcome menu
            // in their last language) rather than auto-opening a brand new
            // symptomizer journey.
            val latest = sessionService.findLatestSession(
                clinicId = clinic.id,
                platform = request.user.platform,
                platformUserId = request.user.id,
            )
            val isPostConclusion = latest != null && latest.status == "concluded"
            val isLanguageOp = request.text == "/language" ||
                request.callbackData?.startsWith("lang:") == true

            // Issue #12 — consent comes before everything but a language switch.
            val consented = sessionService.hasConsent(clinic.id, request.user.platform, request.user.id)
            val isConsentTurn = request.text == CONSENT_COMMAND ||
                request.callbackData?.startsWith(CONSENT_CALLBACK_PREFIX) == true
            if (isConsentTurn || (!consented && !isLanguageOp)) {
                val session = sessionService.startOrResume(
                    clinicId = clinic.id,
                    platform = request.user.platform,
                    platformUserId = request.user.id,
                    languageHint = latest?.language ?: request.user.languageCode,
                )
                val outcome = when (request.callbackData) {
                    CONSENT_GIVE -> {
                        sessionService.giveConsent(session)
                        IngressOutcomeDto.Welcome(WELCOME_GOALS)
                    }
                    CONSENT_REFUSE -> {
                        sessionService.refuseConsent(session)
                        IngressOutcomeDto.ConsentRefused
                    }
                    else -> IngressOutcomeDto.ConsentRequest(clinic.name)
                }
                call.respond(HttpStatusCode.OK, response(session.language, outcome))
                return@post
            }
            if (isPostConclusion && request.text != "/start" &&
                request.callbackData?.startsWith("goal:") != true &&
                !isLanguageOp
            ) {
                call.respond(HttpStatusCode.OK, response(latest.language, IngressOutcomeDto.Welcome(WELCOME_GOALS)))
                return@post
            }

            val session = sessionService.startOrResume(
                clinicId = clinic.id,
                platform = request.user.platform,
                platformUserId = request.user.id,
                // Persist the user's chosen language across sessions: a new
                // session inherits the language of their last session (set via
                // /language), falling back to the client locale only for a
                // brand-new user.
                languageHint = latest?.language ?: request.user.languageCode,
            )
            val lang = session.language

            // AC-W03362.5/.6/.7 — a session awaiting booking confirmation reads
            // this turn as a confirm/decline response. `/start` still escapes.
            val pending = sessionService.pendingBooking(session)
            if (pending != null && request.text != "/start") {
                val result = when (request.callbackData) {
                    "booking:confirm" -> sessionService.confirmPendingBooking(session)
                    "booking:decline" -> sessionService.declinePendingBooking(session)
                    else -> StepResult.ConfirmSlot(
                        null, pending.doctorDisplayName, pending.slotAt, pending.slotEnd,
                    )
                }
                call.respond(HttpStatusCode.OK, response(lang, renderStepResult(result, lang, clinicZone(clinic))))
                return@post
            }

            val outcome: IngressOutcomeDto = when {
                request.text == "/start" -> {
                    // Hard reset: cancel any active session so the next user
                    // message creates a fresh one.
                    if (session.currentAlgorithmId != null) {
                        sessionService.cancelActive(session.id)
                    }
                    IngressOutcomeDto.Welcome(WELCOME_GOALS)
                }
                request.text == "/language" -> IngressOutcomeDto.LanguagePicker(clinic.allowedLanguages)
                request.callbackData?.startsWith("goal:") == true -> {
                    val goalId = request.callbackData.removePrefix("goal:")
                    // Re-picking "symptom_consultation" mid-walk is an explicit
                    // restart intent — cancel the active session.
                    if (goalId == "symptom_consultation" && session.currentAlgorithmId != null) {
                        sessionService.cancelActive(session.id)
                    }
                    handleGoalSelection(goalId)
                }
                request.callbackData?.startsWith("lang:") == true -> handleLanguageSwitch(
                    sessionId = session.id,
                    requestedLang = request.callbackData.removePrefix("lang:"),
                    sessionService = sessionService,
                )
                // AC-TXXAZG.2 — a tap on a TreePicker button starts the walk
                // with no LLM call. Mid-walk the payload is a stale button and
                // falls through to the ordinary step.
                request.callbackData?.startsWith(TREE_CALLBACK_PREFIX) == true &&
                    session.currentAlgorithmId == null -> renderStepResult(
                    sessionService.pickAlgorithm(
                        session,
                        request.callbackData.removePrefix(TREE_CALLBACK_PREFIX).toLongOrNull(),
                    ),
                    lang,
                    clinicZone(clinic),
                )
                request.callbackData?.startsWith("cta:") == true ->
                    // Booking-DISABLED fallback only (unreachable in the pilot,
                    // where BOOK_APPOINTMENT surfaces as ConfirmSlot). Same
                    // user-visible string as the booking goal stub.
                    IngressOutcomeDto.GoalPrompt(GoalPromptKind.BOOKING_COMING_SOON)
                request.text.isNullOrBlank() && request.callbackData.isNullOrBlank() ->
                    IngressOutcomeDto.Welcome(WELCOME_GOALS)
                else -> {
                    val userText = request.text ?: request.callbackData.orEmpty()
                    renderStepResult(sessionService.applyStep(session, userText), lang, clinicZone(clinic))
                }
            }

            // A patient who switched language before consenting is asked for
            // consent straight away, in the language they just chose.
            if (!consented && outcome is IngressOutcomeDto.LanguageChanged) {
                call.respond(
                    HttpStatusCode.OK,
                    IngressResponseDto(
                        lang = outcome.language,
                        outcomes = listOf(outcome, IngressOutcomeDto.ConsentRequest(clinic.name)),
                    ),
                )
                return@post
            }

            call.respond(HttpStatusCode.OK, response(lang, outcome))
        }
    }
}

/**
 * FR-QS8646 (issue #11) — a `PATIENT_ACCOUNT` session is keyed on a patient
 * account, and the account is proven by a patient token in `Authorization:
 * Bearer`, not taken from the body. Responds and returns `false` unless the
 * token is live (else 401), was issued for this clinic and stands for the
 * account the body names (else 403). So a token for clinic A gets nothing from
 * clinic B, and a revoked token gets nothing anywhere.
 */
private suspend fun ApplicationCall.patientAuthorized(
    claimedAccountId: String,
    clinic: Clinic,
    resolvePatient: (String) -> PatientIdentity?,
): Boolean {
    val token = request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith(BEARER_PREFIX, ignoreCase = true) }
        ?.substring(BEARER_PREFIX.length)
        ?.trim()
    val identity = token?.takeIf { it.isNotEmpty() }?.let(resolvePatient)
    if (identity == null) {
        respond(HttpStatusCode.Unauthorized, BotIngressErrorResponse("patient_token_invalid"))
        return false
    }
    if (identity.clinicId != clinic.id || identity.accountId.toString() != claimedAccountId) {
        respond(HttpStatusCode.Forbidden, BotIngressErrorResponse("patient_token_forbidden"))
        return false
    }
    return true
}

private fun response(lang: String, outcome: IngressOutcomeDto): IngressResponseDto =
    IngressResponseDto(lang = lang, outcomes = listOf(outcome))

/** AC-W3WDWH.5 (entry) — map a `goal:<id>` callback to its semantic prompt. */
private fun handleGoalSelection(goalId: String): IngressOutcomeDto = IngressOutcomeDto.GoalPrompt(
    when (goalId) {
        "symptom_consultation" -> GoalPromptKind.MAIN_COMPLAINT
        "appointment_booking" -> GoalPromptKind.BOOKING_COMING_SOON
        "service_info" -> GoalPromptKind.SERVICE_INFO_COMING_SOON
        else -> GoalPromptKind.UNKNOWN_GOAL
    },
)

/**
 * AC-W3WDWH.3 — handle a `lang:<code>` callback. Switches the session's language
 * via [SessionService.setLanguage] (which enforces `allowed_languages`) and emits
 * the semantic switch outcome; `messaging` renders the confirmation in the new
 * language.
 */
private fun handleLanguageSwitch(
    sessionId: Long,
    requestedLang: String,
    sessionService: SessionService,
): IngressOutcomeDto = try {
    val updated = sessionService.setLanguage(sessionId, requestedLang)
    IngressOutcomeDto.LanguageChanged(updated.language)
} catch (e: LanguageNotAllowedException) {
    IngressOutcomeDto.LanguageNotAllowed(requestedLang)
}

/**
 * AC-W3WDWH.5/.6/.7 + FR-VWRNDR — map a [StepResult] to one semantic outcome.
 * Algorithm-tree text is localized here ([localize]); chrome stays in `messaging`.
 */
private fun renderStepResult(
    result: StepResult,
    lang: String,
    zone: String = "UTC",
): IngressOutcomeDto = when (result) {
    is StepResult.NextPrompt -> IngressOutcomeDto.NextQuestion(
        nodeId = result.nodeId,
        text = localize(result.text, lang),
        options = result.options.toOptionDtos(lang),
    )
    is StepResult.ButtonOnlyPrompt -> IngressOutcomeDto.ButtonOnly(
        nodeId = result.nodeId,
        text = localize(result.text, lang),
        options = result.options.toOptionDtos(lang),
    )
    is StepResult.RepromptPrompt -> IngressOutcomeDto.Reprompt(
        reason = result.reason.toWire(),
        text = result.text?.let { localize(it, lang) },
        options = result.options.toOptionDtos(lang),
    )
    is StepResult.ConclusionPrompt ->
        IngressOutcomeDto.Conclusion(conclusionBody(result.node, lang), result.node.clinicAction)
    is StepResult.NoAlgorithmMatch -> IngressOutcomeDto.NoAlgorithmMatch
    is StepResult.TreePickerPrompt -> IngressOutcomeDto.TreePicker(
        options = result.trees.map {
            OptionDto(value = "$TREE_CALLBACK_PREFIX${it.algorithmId}", label = localize(it.name, lang))
        },
    )
    is StepResult.ConfirmSlot -> IngressOutcomeDto.ConfirmSlot(
        body = result.node?.let { conclusionBody(it, lang) },
        doctorName = result.doctorDisplayName,
        slotAt = result.slotAt,
        slotEnd = result.slotEnd,
        clinicZone = zone,
    )
    is StepResult.NoSlots -> IngressOutcomeDto.NoSlots(conclusionBody(result.node, lang))
    is StepResult.BookingConfirmed -> IngressOutcomeDto.BookingConfirmed(
        doctorName = result.doctorDisplayName,
        slotAt = result.slotAt,
        clinicZone = zone,
    )
    StepResult.BookingContactClinic -> IngressOutcomeDto.BookingContactClinic
}

/**
 * Build the localized conclusion body (urgency + diagnosis + action + tests) as
 * concrete fields. The clinic-action CTA and all chrome (icon, labels, layout)
 * are the frontend's job. Tests are `tests` then `additionalTests`, each with its
 * localized prep note when `ConclusionNode.preparation` has one.
 */
private fun conclusionBody(node: ConclusionNode, lang: String): ConclusionBodyDto {
    val tests = (node.tests + node.additionalTests).map { name ->
        val prep = node.preparation[name]?.let { localize(it, lang) }?.takeIf { it.isNotBlank() }
        TestItemDto(name = name, prep = prep)
    }
    return ConclusionBodyDto(
        urgency = node.urgency,
        diagnosis = localize(node.diagnosis, lang),
        action = localize(node.action, lang),
        tests = tests,
    )
}

/** The clinic's IANA display timezone ([Clinic.timezone]). */
internal fun clinicZone(clinic: Clinic): String = clinic.timezone

private fun LlmRejectedException.Reason.toWire(): RejectReason = when (this) {
    LlmRejectedException.Reason.OUT_OF_SET -> RejectReason.OUT_OF_SET
    LlmRejectedException.Reason.LOW_CONFIDENCE -> RejectReason.LOW_CONFIDENCE
    LlmRejectedException.Reason.NULL_PICK -> RejectReason.NULL_PICK
    LlmRejectedException.Reason.NON_SYMPTOM_INTENT -> RejectReason.NON_SYMPTOM_INTENT
}

private fun List<PromptOption>.toOptionDtos(lang: String): List<OptionDto> =
    map { OptionDto(value = it.value, label = localize(it.label, lang)) }

private fun localize(map: Map<String, String>, lang: String): String =
    map[lang] ?: map["en"] ?: map.values.firstOrNull() ?: ""
