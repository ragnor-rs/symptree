package com.symptree.core.plugins

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import kotlinx.serialization.json.Json

/**
 * The JSON settings every HTTP response body is encoded with. The golden
 * ingress fixtures under `contracts/` are encoded with this same instance, so a
 * change here changes the fixtures too.
 */
internal val WireJson: Json = Json {
    prettyPrint = false
    ignoreUnknownKeys = true
    encodeDefaults = true
}

fun Application.configureSerialization() {
    install(ContentNegotiation) {
        json(WireJson)
    }
}
