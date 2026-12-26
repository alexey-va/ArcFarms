package ru.ruscrafting.farms.paper.farm.care

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Material
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.farms.domain.FarmCarePlanner
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class FarmStormCoversTest : FunSpec({
    fun patch(world: String, width: Int, length: Int) = (1..width).flatMap { x ->
        (1..length).map { z -> FarmPlotPosition(world, x, 64, z) }
    }

    test("solo and group anchors stay on the actual outer edge and span both orientations of the entire field") {
        for (count in listOf(8, 16, 23)) for ((width, length) in listOf(11 to 27, 21 to 13)) {
            val beds = patch("sp11", width, length).filterNot { it.x in 4..6 && it.z in 4..6 }
            val anchors = stormAnchors(beds, count, 3)
            anchors.map { it.position }.distinct().size shouldBe count
            anchors.all { it.role == FarmCareRole.COVER_ANCHOR && !it.complete } shouldBe true
            FarmCarePlanner.required(anchors) shouldBe count
            anchors.all { it.position.x == 1.5 || it.position.x == width + .5 ||
                it.position.z == 1.5 || it.position.z == length + .5 } shouldBe true
            val model = FarmStormCoverModel(anchors.map { it.copy(progress = 1) })
            val parts = model.parts()
            parts.count { it.key == "ridge" } shouldBe 1
            parts.count { it.key.startsWith("tie:") } shouldBe count
            parts.count { it.key.startsWith("edge:") } shouldBe count
            val cloth = parts.filter { it.key.startsWith("panel:") }.flatMap { part ->
                val t = part.transform
                buildList {
                    for (x in 0..1) for (z in 0..1) add(t.leftRotation.transform(
                        Vector3f(x.toFloat(), 0f, z.toFloat()).mul(t.scale)).add(t.translation))
                }
            }
            (model.x + cloth.minOf { it.x } < 1.0 && model.x + cloth.maxOf { it.x } > width + 1.0) shouldBe true
            (model.z + cloth.minOf { it.z } < 1.0 && model.z + cloth.maxOf { it.z } > length + 1.0) shouldBe true
            cloth.all { it.y > 2.6f } shouldBe true
        }
    }

    test("a diagonal terrace stays under the eaves to the last block corner without covering the next terrace") {
        val beds = (0..54).flatMap { x -> (0..8).map { z -> FarmPlotPosition("sp11", 151 + x, 48, 440 + x + z) } }
        val anchors = stormAnchors(beds, 8, 7)
        val field = FarmStormFootprint.fit(anchors, beds)
        (field.halfWidth < 4f && field.halfLength > 40f) shouldBe true
        for (bed in beds) for (ix in 0..1) for (iz in 0..1) {
            val x = bed.x + ix - field.x
            val z = bed.z + iz - field.z
            (abs(cos(field.yaw) * x - sin(field.yaw) * z) < field.halfWidth) shouldBe true
            (abs(sin(field.yaw) * x + cos(field.yaw) * z) < field.halfLength) shouldBe true
        }
    }

    test("rounded beds keep extreme cells, all stakes lower once and the common roof spreads after each click") {
        val beds = patch("sp11", 15, 15).filter { (it.x - 8) * (it.x - 8) + (it.z - 8) * (it.z - 8) <= 49 }
        val anchors = stormAnchors(beds, 8, 1)
        anchors.minOf { it.position.x } shouldBe 1.5
        anchors.maxOf { it.position.x } shouldBe 15.5
        anchors.minOf { it.position.z } shouldBe 1.5
        anchors.maxOf { it.position.z } shouldBe 15.5
        val order = listOf(7, 4, 5, 6, 2, 1, 0, 3)
        var span = 0f
        for (done in 0..8) {
            val targets = anchors.map { if (it.id in order.take(done)) it.copy(progress = 1) else it }
            val parts = FarmStormCoverModel(targets).parts()
            val opened = parts.first { it.key.startsWith("panel:") }.transform.scale.x
            (opened > span) shouldBe true
            span = opened
            parts.count { it.glowing } shouldBe 8 - done
            parts.count { it.key.startsWith("tie:") } shouldBe done
            parts.filter { it.key.startsWith("stake:") }.all { it.transform.translation.y == 0f } shouldBe true
            parts.count { it.key.startsWith("stake:") && it.transform.scale.y < 1.2f } shouldBe done
            parts.map { it.key }.distinct().size shouldBe parts.size
        }
    }

    test("saved tension is restored once, final click ends work immediately and old timers cannot remove a new field") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val beds = patch(fixture.world.name, 9, 12)
            beds.forEach { fixture.world.getBlockAt(it.x, it.y, it.z).type = Material.FARMLAND }
            val anchors = stormAnchors(beds, 8, 1).map { if (it.id == 0) it else it.copy(progress = 1) }
            val state = FarmShiftState(phase = FarmPhase.CARE, sequence = 12, placementSequence = 4,
                careType = FarmCareType.STORM_COVERS, careTargets = anchors, preparationPatch = beds)
            val runtime = fixture.runtime(state)
            val handles = mutableListOf<PacketBlockDisplay>()
            every { fixture.port.guarded(any(), any()) } answers { secondArg<() -> Unit>()() }
            every { fixture.displays.spawnBlock(any(), any()) } answers {
                mockk<PacketBlockDisplay>(relaxed = true) { every { isValid } returns true }.also(handles::add)
            }
            val covers = FarmStormCovers(fixture.displays, fixture.port, fixture.port)
            covers.reconcile(runtime)
            covers.reconcile(runtime)
            val before = FarmStormCoverModel(anchors).parts()
            handles.size shouldBe before.size
            val actor = UUID.randomUUID()
            val final = FarmShiftEngine.advanceCare(state, 0, actor)
            final.contribution shouldBe 1
            final.state.phase shouldBe FarmPhase.HARVESTING
            FarmShiftEngine.advanceCare(final.state, 0, actor).accepted shouldBe false
            runtime.state = final.state
            covers.reconcile(runtime)
            handles.size shouldBe FarmStormCoverModel(final.state.careTargets).parts().size
            before.forEachIndexed { index, part ->
                if (part.key.startsWith("panel:")) verify(exactly = 1) { handles[index].interpolationDuration = 7 }
            }
            covers.end(runtime)
            covers.end(runtime)
            runtime.state = final.state.copy(careTargets = emptyList(), careType = null)
            covers.reconcile(runtime)
            handles.forEach { display -> verify(exactly = 0) { display.remove() } }
            val old = handles.size
            runtime.state = state.copy(placementSequence = 5)
            covers.reconcile(runtime)
            handles.size shouldBe old + before.size
            fixture.runDelayedTasks() shouldBe listOf(120L)
            handles.drop(old).forEach { display -> verify(exactly = 0) { display.remove() } }
            covers.clearAll()
            handles.forEach { display -> verify(exactly = 1) { display.remove() } }
            fixture.world.getBlockAt(8, 64, 8).type shouldBe Material.FARMLAND
        } }
    }
})
