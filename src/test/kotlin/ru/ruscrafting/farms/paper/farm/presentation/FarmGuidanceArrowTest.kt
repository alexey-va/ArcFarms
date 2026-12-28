package ru.ruscrafting.farms.paper.farm.presentation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Display
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility
import ru.ruscrafting.farms.paper.farm.incident.pest.FarmPestIncident
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceArrow
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceArrows
import kotlin.math.abs

class FarmGuidanceArrowTest : FunSpec({
    test("the tip is grounded at its billboard pivot at every scale") {
        for (size in listOf(.5f, 1f, 1.25f)) {
            val parts = WorksiteGuidanceArrow.parts(size)
            parts.size shouldBe 3
            val corners = parts.flatMap { pose ->
                buildList {
                    for (x in 0..1) for (y in 0..1) for (z in 0..1) {
                        add(Vector3f(x.toFloat(), y.toFloat(), z.toFloat())
                            .mul(pose.scale).rotate(pose.leftRotation).add(pose.translation))
                    }
                }
            }
            (abs(corners.minOf { it.y }) < .0001f) shouldBe true
            (abs(corners.maxOf { it.y } - 1.15f * size) < .0001f) shouldBe true
            (abs(corners.minOf { it.x } + .5f * size) < .0001f) shouldBe true
            (abs(corners.maxOf { it.x } - .5f * size) < .0001f) shouldBe true
        }
    }

    test("two workers share exactly one steady arrow, losing access or finishing retires only their own guides") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val owner = WorksiteGuidanceArrows(fixture.displays)
            val first = fixture.paper.addPlayer("Scout").uniqueId
            val second = fixture.paper.addPlayer("Farmer").uniqueId
            val tip = Location(fixture.world, 12.5, 68.0, 12.5)
            val color = Color.fromRGB(0xBE52D6)
            val anchor = WorksiteGuidanceArrows.Anchor(tip, color, FarmFieldPoiVisibility.fullField(1f))
            val parts = mutableListOf<PacketBlockDisplay>()
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }.also(parts::add)
            }
            repeat(10) { owner.reconcile(mapOf(anchor to setOf(first, second))) }
            owner.reconcile(mapOf(anchor to setOf(second)))
            val moved = anchor.copy(at = tip.clone().add(1.0, .05, .25))
            owner.reconcile(mapOf(moved to setOf(second)))
            parts.size shouldBe 3
            for (part in parts) {
                verify(exactly = 1) {
                    part.teleportDuration = 4
                    part.teleport(moved.at)
                    part.billboard = Display.Billboard.VERTICAL
                    part.isVisibleByDefault = false
                    part.isGlowing = true
                    part.glowColorOverride = color
                    part.viewRange = 3f
                    part.brightness = Display.Brightness(15, 15)
                    part.showTo(first)
                    part.showTo(second)
                    part.hideFrom(first)
                }
                verify(exactly = 0) { part.hideFrom(second) }
            }
            owner.reconcile(emptyMap())
            owner.clear()
            for (part in parts) verify(exactly = 1) { part.remove() }
        } }
    }

    test("a distant pest gets one red arrow, the nearby attacker and the next apple event get none") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.PESTS))
            val pest = Location(fixture.world, 40.5, 65.0, 8.5)
            val near = fixture.paper.addPlayer("Attacker").apply { teleport(pest.clone().add(1.0, 0.0, 0.0)) }
            val far = fixture.paper.addPlayer("SearchParty").apply { teleport(pest.clone().subtract(32.0, 0.0, 0.0)) }
            val pests = mockk<FarmPestIncident>()
            every { pests.locations(runtime) } returns listOf(pest)
            every { fixture.port.guarded(any(), any()) } answers { secondArg<() -> Unit>().invoke() }
            val parts = mutableListOf<PacketBlockDisplay>()
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                secondArg<BlockData>().material shouldBe Material.RED_CONCRETE
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }.also(parts::add)
            }
            val guidance = FarmGuidanceController(
                { fixture.settings }, fixture.port, fixture.port, fixture.port, mockk(), mockk(),
                FarmHarvestGuidance(mockk()), mockk(), { listOf(runtime) }, mockk(), pests, mockk(), fixture.displays,
            )
            repeat(3) { guidance.emit() }
            parts.size shouldBe 3
            runtime.state = FarmShiftState(phase = FarmPhase.CARE, careType = FarmCareType.APPLE_HARVEST)
            guidance.emit()
            parts.size shouldBe 3
            for (part in parts) {
                verify(exactly = 1) { part.showTo(far.uniqueId) }
                verify(exactly = 0) { part.showTo(near.uniqueId) }
                verify(exactly = 1) { part.remove() }
            }
        } }
    }
})
