package com.symptree.core.symptomizer

/**
 * Local algorithm fixture for `SessionServiceTest`.
 *
 * Three-node shape mirroring the `WalkerTest` fixture so the deterministic
 * walker behavior is well-understood: q1 -> {yes: demo_emergency, no: q2};
 * q2 -> {yes/no: demo_emergency}.
 */
internal object SessionServiceFixtures {
    fun threeNodeAlgorithm(key: String, version: String): Algorithm = Algorithm(
        algorithmId = key,
        version = version,
        metadata = AlgorithmMetadata(
            name = mapOf("ru" to "Тест", "en" to "Test"),
            category = "neurology",
            ageGroup = "adult",
            estimatedTimeMinutes = 1,
        ),
        entryPoint = "q1",
        nodes = mapOf(
            "q1" to QuestionNode(
                id = "q1",
                text = mapOf("ru" to "Внезапно?", "en" to "Sudden?"),
                options = listOf(
                    Option("yes", mapOf("ru" to "Да", "en" to "Yes"), next = "demo_emergency"),
                    Option("no", mapOf("ru" to "Нет", "en" to "No"), next = "q2"),
                ),
            ),
            "q2" to QuestionNode(
                id = "q2",
                text = mapOf("ru" to "Долго?", "en" to "Long?"),
                options = listOf(
                    Option("yes", mapOf("ru" to "Да", "en" to "Yes"), next = "demo_emergency"),
                    Option("no", mapOf("ru" to "Нет", "en" to "No"), next = "demo_emergency"),
                ),
            ),
            "demo_emergency" to ConclusionNode(
                id = "demo_emergency",
                urgency = Urgency.EMERGENCY,
                diagnosis = mapOf("ru" to "Тест", "en" to "Test"),
                action = mapOf("ru" to "Тест", "en" to "Test"),
                specialist = null,
                clinicAction = ClinicAction.BYPASS_APPOINTMENT,
                followUpDays = null,
            ),
        ),
    )
}
