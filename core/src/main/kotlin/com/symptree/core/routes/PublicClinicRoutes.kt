package com.symptree.core.routes

import com.symptree.core.db.ClinicRepo
import com.symptree.core.model.toPublicProfile
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

@Serializable
private data class PublicErrorResponse(val error: String)

/**
 * Mounts `GET /api/v1/clinics/{slug}/profile` (issue #18, AC-TT7WZ2.4).
 *
 * Public: it takes no credential, so a per-clinic app build can configure itself
 * from it holding no admin key. It answers with [com.symptree.core.model.ClinicProfile]
 * and nothing else of the clinic row. An unknown slug and a disabled clinic both
 * answer 404 with the same body, so the endpoint does not reveal that a disabled
 * clinic exists.
 */
fun Route.publicClinicRoutes(repo: ClinicRepo) {
    get("/api/v1/clinics/{slug}/profile") {
        val clinic = repo.findBySlug(call.parameters["slug"].orEmpty())
        if (clinic == null || !clinic.isActive) {
            call.respond(HttpStatusCode.NotFound, PublicErrorResponse("not_found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, clinic.toPublicProfile())
    }
}
