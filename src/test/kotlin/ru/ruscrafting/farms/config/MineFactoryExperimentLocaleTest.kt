package ru.ruscrafting.farms.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.opentest4j.TestAbortedException
import java.nio.file.Path

class MineFactoryExperimentLocaleTest : FunSpec({
    val bundled = Path.of(requireNotNull(System.getProperty("arcfarms.projectDir"))).resolve("src/main/resources")
    fun prompts(root: Path, language: String) = root.readProfileConfig("lang/$language.yml")
        .map<String>("mine.expedition.experiment", emptyMap())

    for (language in listOf("ru", "en")) {
        test("bundled $language factory prompts have valid controls and progress placeholders") {
            val expected = setOf(
                "rock-pry",
                "rock-free",
                "rock-context",
                "rock-context-short",
                "cooling-pickup",
                "cooling-context",
                "cooling-context-short",
                "cooling-connected",
                "cooling-progress",
                "cooling-finished",
                "crane-context",
                "crane-console", "crane-landing",
                "crane-grab",
                "crane-lift",
                "crane-lower",
                "crane-move",
                "crane-steer", "crane-stop", "crane-coast", "crane-aligned",
                "crane-left",
                "crane-right",
                "crane-forward",
                "crane-back",
                "crane-miss", "crane-brake",
                "busy",
            )
            val section = prompts(bundled, language)
            section.keys shouldBe expected
            section.forEach { (key, text) ->
                withClue("$language/$key") {
                    text.isNotBlank() shouldBe true
                    listOf("ПКМ", "ЛКМ", "Shift", "Right-click").any { it in text } shouldBe false
                    val placeholders = Regex("<([a-z][a-z0-9_-]*)>").findAll(text).map { it.groupValues[1] }.toSet()
                    placeholders shouldBe if (key == "cooling-progress") setOf("percent") else emptySet()
                }
            }
        }
    }

    test("tracked factory prompts match the bundled locales") {
        val ops = System.getProperty("ruscrafting.opsRoot")?.let(Path::of)
            ?: throw TestAbortedException("RusCrafting ops checkout is not configured")
        for (language in listOf("ru", "en")) {
            val expected = prompts(bundled, language)
            for (profile in listOf("classic", "classic_survival", "parkour")) {
                withClue("$profile/$language") {
                    prompts(ops.resolve("$profile/plugins/ArcFarms"), language) shouldBe expected
                }
            }
        }
    }
})
