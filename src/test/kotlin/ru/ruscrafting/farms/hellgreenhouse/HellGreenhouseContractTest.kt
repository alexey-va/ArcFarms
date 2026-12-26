package ru.ruscrafting.farms.hellgreenhouse

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.command.Command
import org.bukkit.entity.Player
import ru.arc.config.Config
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.domain.FarmHellGreenhouseRules
import ru.ruscrafting.farms.paper.ArcFarmsCommand
import ru.ruscrafting.farms.paper.ArcFarmsMenu
import ru.ruscrafting.farms.paper.ArcFarmsService
import java.nio.file.Files
import java.nio.file.Path

/** Old saves remain readable. Neither configuration nor an admin event can start a new plantation. */
class HellGreenhouseContractTest : FunSpec({
    test("new profiles omit the plantation and old profiles keep only recovery settings") {
        val root = resourceRoot()
        val path = root.resolve("config.yml")
        val prefix = "farm-zones.communal_farm.special-incidents.hell-greenhouse"
        val config = Config(root, "config.yml")
        config.intOrNull("$prefix.quota") shouldBe null
        val bundled = ArcFarmsConfig.inspect(root).farms.single()
        bundled.specialIncidents.hellGreenhouse shouldBe FarmHellGreenhouseRules()
        bundled.incidentTypes.map { it.name } shouldNotContain "HELL_GREENHOUSE"

        val oldProfile = Files.readString(path)
            .replace("incident-types: [", "incident-types: [HELL_GREENHOUSE, ")
            .replaceFirst("    special-incidents:", "    special-incidents:\n      hell-greenhouse: {quota: 7}")
        oldProfile.lines().count { "incident-types: [HELL_GREENHOUSE," in it } shouldBe bundled.orders.size + 1
        Files.writeString(path, oldProfile)
        val legacy = ArcFarmsConfig.inspect(root).farms.single()
        legacy.specialIncidents.hellGreenhouse.quota shouldBe 7
        legacy.incidentTypes shouldBe bundled.incidentTypes
        legacy.orders.map { it.incidentTypes } shouldBe bundled.orders.map { it.incidentTypes }
    }

    test("greenhouse config rejects quota outside 1..8") {
        val root = resourceRoot()
        Config(root, "config.yml").apply {
            setInt("farm-zones.communal_farm.special-incidents.hell-greenhouse.quota", 9)
            saveStrict()
        }
        shouldThrow<IllegalArgumentException> { ArcFarmsConfig.inspect(root) }
    }

    test("admin event rejects the retired plantation and still starts barn fire") {
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { hasPermission("arcfarms.admin") } returns true
        }
        val service = mockk<ArcFarmsService>(relaxed = true) { every { adminSetFarmStageAsync(any(), any(), any()) } returns java.util.concurrent.CompletableFuture.completedFuture(true) }
        val command = ArcFarmsCommand(service, mockk(relaxed = true), mockk<ArcFarmsMenu>(relaxed = true)) { java.util.concurrent.CompletableFuture.completedFuture(Unit) }

        command.onCommand(player, mockk<Command>(relaxed = true), "arcfarms", arrayOf("admin", "event", "communal_farm", "hell-greenhouse"))

        verify(exactly = 0) { service.adminSetFarmStageAsync(any(), any(), any()) }

        command.onCommand(player, mockk<Command>(relaxed = true), "arcfarms", arrayOf("admin", "event", "communal_farm", "barn-fire"))
        verify(exactly = 1) { service.adminSetFarmStageAsync(player, "communal_farm", "barn-fire") }
    }

    test("both locale catalogs contain the greenhouse message family") {
        val root = resourceRoot()
        val settings = ArcFarmsConfig.inspect(root)
        ArcFarmsLocale.requiredPaths(settings).filter { it.contains("hell-greenhouse") }.isNotEmpty() shouldBe true
        listOf("ru", "en").forEach { language ->
            val locale = Config(root, "lang/$language.yml")
            listOf(
                "farm.entry-hell-greenhouse",
                "farm.hell-greenhouse.started",
                "farm.hell-greenhouse.started-subtitle",
                "farm.hell-greenhouse.bossbar",
                "farm.hell-greenhouse.required",
                "farm.hell-greenhouse.picked",
                "farm.hell-greenhouse.cooled",
                "farm.hell-greenhouse.too-early",
                "farm.hell-greenhouse.hands-full",
                "farm.hell-greenhouse.empty-hands",
                "farm.hell-greenhouse.hot-burst",
                "farm.hell-greenhouse.evacuate",
                "farm.hell-greenhouse.quota-required",
                "farm.hell-greenhouse.success",
                "farm.hell-greenhouse.partial",
                "farm.hell-greenhouse.timeout",
                "farm.hell-greenhouse.vat",
                "farm.hell-greenhouse.exit",
                "farm.hell-greenhouse.pepper",
                "incident.hell-greenhouse.name",
            ).forEach { key -> locale.stringOrNull(key).orEmpty().isNotBlank() shouldBe true }
        }
    }
}) {
    companion object {
        private fun resourceRoot(): Path {
            val project = Path.of(requireNotNull(System.getProperty("arcfarms.projectDir")))
            val root = Files.createTempDirectory("arcfarms-hell-greenhouse")
            Files.copy(project.resolve("src/main/resources/config.yml"), root.resolve("config.yml"))
            Files.createDirectories(root.resolve("lang"))
            listOf("ru", "en").forEach { language ->
                Files.copy(project.resolve("src/main/resources/lang/$language.yml"), root.resolve("lang/$language.yml"))
            }
            root.toFile().walkBottomUp().forEach { it.deleteOnExit() }
            return root
        }
    }
}
