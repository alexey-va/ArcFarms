package ru.ruscrafting.farms.paper.farm.presentation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.particle.PaperViewerParticles
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.mockFarmPacketTextDisplay
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import ru.ruscrafting.farms.paper.platform.PaperFarmTextDisplayRenderer

class FarmPortalPacketVisualTest : FunSpec({
    test("one sparse portal pulse per viewer leaves the persistent frame clear") {
        val world = mockk<World>()
        val portal = mockk<Interaction> {
            every { location } answers { Location(world, 12.5, 65.0, 12.5) }
            every { interactionWidth } returns 3.6f
            every { interactionHeight } returns 3.0f
        }
        val viewer = mockk<Player>()
        val particles = mockk<PaperViewerParticles>(relaxed = true)
        FarmPortalRenderer.render(portal, emptyList(), particles)
        FarmPortalRenderer.render(portal, listOf(viewer), particles)
        verify(exactly = 1) {
            particles.emit(viewer, match { it.x == 12.5 && it.y == 66.05 && it.z == 12.5 },
                Particle.REVERSE_PORTAL, 4, 3.6f * 0.21, 3.0f * 0.2, 3.6f * 0.21, 0.025)
        }
        confirmVerified(particles)
    }

    test("threshold follows the actual square hitbox and leaves a clear opening on all sides") {
        for ((width, height) in listOf(1f to 1f, 3.6f to 3.2f, 8f to 8f)) {
            val parts = FarmPortalRenderer.raidFrame(width, height)
            val floor = parts.filter { it.billboard == Display.Billboard.FIXED }
            val arch = parts.filter { it.billboard == Display.Billboard.VERTICAL }
            floor.size shouldBe 4
            arch.size shouldBe 5
            val half = width / 2
            floor.count { it.pose.scale.z == width } shouldBe 2
            floor.count { it.pose.scale.x == width - .2f } shouldBe 2
            for ((pose, facing) in parts) {
                for (x in 0..1) for (y in 0..1) for (z in 0..1) {
                    val corner = Vector3f(x.toFloat(), y.toFloat(), z.toFloat()).mul(pose.scale)
                        .rotate(pose.leftRotation).add(pose.translation)
                    (kotlin.math.abs(corner.x) <= half + .0001f && kotlin.math.abs(corner.z) <= half + .0001f) shouldBe true
                    (corner.y > 0f && corner.y < height) shouldBe true
                    if (facing == Display.Billboard.VERTICAL && corner.y < height * .6f) {
                        (kotlin.math.abs(corner.x) > width / 3) shouldBe true
                    }
                }
            }
        }
    }

    test("delivery traces the entry square with low walls and a free-standing arrow below the caption") {
        for ((width, height) in listOf(1f to 1f, 3.6f to 3.2f, 8f to 8f)) {
            val parts = FarmPortalRenderer.deliveryFrame(width, height)
            val walls = parts.filter { it.billboard == Display.Billboard.FIXED }
            walls.size shouldBe 4
            walls.count { it.pose.scale.z == width } shouldBe 2
            walls.count { it.pose.scale.x == width - .2f } shouldBe 2
            (parts.size - walls.size) shouldBe 3
            for ((pose, facing) in parts) {
                for (x in 0..1) for (y in 0..1) for (z in 0..1) {
                    val point = Vector3f(x.toFloat(), y.toFloat(), z.toFloat()).mul(pose.scale)
                        .rotate(pose.leftRotation).add(pose.translation)
                    (kotlin.math.abs(point.x) <= width / 2 + .0001f && kotlin.math.abs(point.z) <= width / 2 + .0001f) shouldBe true
                    if (facing == Display.Billboard.FIXED) (point.y in 0f..0.4f) shouldBe true
                    else (point.y > .39f && point.y < height) shouldBe true
                }
            }
        }
    }

    test("both portals glow with particles off, reuse their frame and retire every handle on switch or clear") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val runtime = fixture.runtime(FarmShiftState(phase = FarmPhase.INCIDENT, sequence = 4,
                incidentType = FarmIncidentType.FOOD_DELIVERY))
            val parts = mutableListOf<PacketBlockDisplay>()
            val labels = mutableListOf<PacketTextDisplay>()
            val groups = mutableListOf<PacketDisplayAudienceGroup>()
            val allowed = slot<(Player) -> Boolean>()
            every { fixture.displays.createAudienceGroup(capture(allowed)) } answers {
                mockk<PacketDisplayAudienceGroup>(relaxed = true).also(groups::add)
            }
            every { fixture.displays.spawnText(any(), any()) } answers {
                mockFarmPacketTextDisplay(firstArg()).also(labels::add)
            }
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                val at = firstArg<Location>().clone()
                mockk<PacketBlockDisplay>(relaxed = true) {
                    every { location } returns at
                    every { isValid } returns true
                }.also(parts::add)
            }
            val particles = mockk<PaperViewerParticles>()
            val owner = FarmActivityPortal(fixture.plugin, fixture.locale, fixture.port, fixture.port,
                fixture.port, PaperFarmTextDisplayRenderer, "test_portal", displays = fixture.displays,
                viewerParticles = particles)
            val point = FarmPointPosition(fixture.world.name, 12.5, 65.0, 12.5, 70f, -23f)
            val style = FarmPortalStyle(3.6f, 3.2f, 3.35, 1.8f, 3, 2f)
            val destination = object : FarmPortalDestination { override fun enter(player: Player) = true }
            val player = fixture.paper.addPlayer("PortalVisitor")
            player.teleport(fixture.location(point))
            fun checkPortal(label: MessageKey, color: Int) {
                val before = parts.size
                owner.ensure(runtime, point, style, label, destination)
                val portal = fixture.world.entities.single(owner::owns) as Interaction
                owner.ensure(runtime, point, style, label, destination)
                owner.update(false)
                fixture.world.entities.single(owner::owns).uniqueId shouldBe portal.uniqueId
                portal.interactionWidth shouldBe style.width
                portal.interactionHeight shouldBe style.height
                parts.size shouldBe before + (if (runtime.state.incidentType == FarmIncidentType.FOOD_DELIVERY) 7 else 9)
                parts.drop(before).forEach { part ->
                    part.location shouldBe Location(fixture.world, 12.5, 65.0, 12.5)
                    verify(exactly = 1) {
                        part.audienceGroup = groups.last()
                        part.isGlowing = true
                        part.glowColorOverride = Color.fromRGB(color)
                        part.brightness = Display.Brightness(15, 15)
                        part.viewRange = 2f
                    }
                }
                val caption = labels.last()
                verify(exactly = 2) {
                    caption.teleport(match { it.y == 68.35 && it.yaw == 0f && it.pitch == 0f })
                    caption.brightness = Display.Brightness(15, 15)
                    caption.audienceGroup = groups.last()
                }
            }
            checkPortal(MessageKey.FARM_ROUTE_PORTAL_LABEL, 0x45c8f5)
            allowed.captured(player) shouldBe true
            every { fixture.port.isAdminEditing(player) } returns true
            allowed.captured(player) shouldBe false
            runtime.state = runtime.state.copy(incidentType = FarmIncidentType.RIVAL_RAID)
            checkPortal(MessageKey.FARM_RIVAL_RAID_PORTAL_LABEL, 0xc778ff)
            labels.size shouldBe 2
            groups.size shouldBe 2
            verify(exactly = 1) { groups.first().close() }
            owner.clear(runtime.settings.id)
            owner.clear(runtime.settings.id)
            parts.forEach { verify(exactly = 1) { it.remove() } }
            labels.forEach { verify(exactly = 1) { it.remove() } }
            groups.forEach { verify(exactly = 1) { it.close() } }
            fixture.world.entities.none(owner::owns) shouldBe true
        } }
    }
})
