package com.symptree.core.symptomizer

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The eval-only tree catalogue under `core/src/test/resources/eval/algorithms/`.
 *
 * Tree selection is scored against these trees, so each names a distinct,
 * realistic complaint topic in its metadata. Everything below the name is
 * placeholder text with no clinical meaning, marked the way the shipped demo
 * tree marks it. The trees are test resources: they are never seeded and never
 * live under `core/src/main/resources/algorithms/`.
 */
class EvalTreeCatalogueTest {

    private val languages = setOf("ru", "kk")

    private val trees: List<Algorithm> by lazy {
        val dir = javaClass.getResource("/eval/algorithms")
            ?: error("eval tree catalogue is missing from the test classpath: /eval/algorithms")
        File(dir.toURI())
            .listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .sortedBy { it.name }
            .map { AlgorithmJson.instance.decodeFromString(Algorithm.serializer(), it.readText()) }
    }

    @Test
    fun `the catalogue holds at least four trees`() {
        assertTrue(trees.size >= MIN_TREES, "expected >= $MIN_TREES eval trees, got ${trees.size}")
    }

    @Test
    fun `every tree has its own key and its own topic in each language`() {
        assertEquals(trees.size, trees.map { it.algorithmId }.toSet().size, "duplicate algorithm_id")
        for (lang in languages) {
            val names = trees.map { it.metadata.name.getValue(lang).trim().lowercase() }
            assertEquals(names.size, names.toSet().size, "two eval trees share a '$lang' topic: $names")
            assertTrue(names.none { it.isBlank() }, "blank '$lang' topic: $names")
        }
    }

    @Test
    fun `every tree passes ingestion validation against RU+KK`() {
        for (tree in trees) {
            AlgorithmIngestionValidator.validate(tree, languages)
        }
    }

    @Test
    fun `every question and conclusion is marked placeholder text`() {
        for (tree in trees) {
            val texts = tree.nodes.values.flatMap { node ->
                when (node) {
                    is QuestionNode -> listOf(node.text)
                    is ConclusionNode -> listOf(node.diagnosis, node.action) + node.preparation.values
                }
            }
            assertTrue(texts.isNotEmpty(), "${tree.algorithmId} carries no text")
            for (text in texts) {
                for ((lang, value) in text) {
                    assertTrue(
                        value.startsWith(PLACEHOLDER_MARKER),
                        "${tree.algorithmId} carries unmarked '$lang' text: $value",
                    )
                }
            }
        }
    }

    @Test
    fun `no eval tree is shipped or seeded`() {
        val shipped = AlgorithmTestFixtures.listFixtureFiles()
            .map { AlgorithmJson.instance.decodeFromString(Algorithm.serializer(), it.readText()).algorithmId }
            .toSet()
        assertEquals(emptySet(), trees.map { it.algorithmId }.toSet() intersect shipped)
    }

    private companion object {
        const val MIN_TREES = 4

        /** The prefix the shipped demo tree puts on every question and conclusion text. */
        const val PLACEHOLDER_MARKER = "ДЕМО"
    }
}
