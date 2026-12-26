package ru.ruscrafting.farms.paper.farm.incident.fire

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.MainHand
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmBlockPassability

class FarmFireHoseVisualTest : FunSpec({
    test("foam advances on a continuous body, holding reuses it and the last water leaves through the tip") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val shot = Shot(fixture)
            val water = shot.cast()
            shot.fire(0)
            val original = shot.active
            (original.size in 5..22) shouldBe true
            val body = original.filter { it.material == Material.LIGHT_BLUE_STAINED_GLASS }
            body.size shouldBe water.path.lastIndex
            body.first().pose.scale.x.toDouble() shouldBe (.14 plusOrMinus 1e-5)
            body.last().pose.scale.x.toDouble() shouldBe (.37 plusOrMinus 1e-5)
            body.zipWithNext().all { (a, b) -> a.pose.scale.x < b.pose.scale.x } shouldBe true
            body.forEachIndexed { index, part ->
                part.end(0f).distance(water.path[index]) shouldBe (0.0 plusOrMinus 1e-5)
                (part.end(1f).distance(water.path[index + 1]) < .013) shouldBe true
            }
            val foam = original.first { it.material == Material.SNOW_BLOCK }
            val beginning = foam.end(0f)
            shot.update(1)
            (foam.end(0f).z > beginning.z) shouldBe true
            for (tick in 2..50) {
                if (tick % 8 == 0) shot.fire(tick)
                shot.update(tick)
                shot.active shouldBe original
            }
            (body.all { it.updates <= 7 }) shouldBe true
            (foam.updates in 50..58) shouldBe true
            shot.update(66)
            shot.active shouldBe original
            shot.update(69)
            val draining = shot.active.filter { it.material == Material.LIGHT_BLUE_STAINED_GLASS }
            (draining.first().end(0f).z > beginning.z + 1.0) shouldBe true
            draining.last().end(1f).distance(water.at(1.0)) shouldBe (0.0 plusOrMinus 1e-5)
            shot.update(71)
            shot.active.isNotEmpty() shouldBe true
            shot.update(72)
            shot.active.isEmpty() shouldBe true
            shot.all.size shouldBe original.size
            shot.all.all { it.removals == 1 } shouldBe true
            shot.runtime.state.contributors.isEmpty() shouldBe true
        }
    }

    test("running across a chunk and turning sharply re-anchors the jet at the current hand and wall") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val shot = Shot(fixture)
            shot.player.gameMode = GameMode.CREATIVE
            for (x in 12..24) for (y in 65..69) fixture.world.getBlockAt(x, y, 24).type = Material.STONE
            for (z in 14..24) for (y in 65..69) fixture.world.getBlockAt(26, y, z).type = Material.STONE
            shot.fire(0)
            for (tick in 1..36) {
                val pose = shot.player.location
                pose.x = 14.5 + .21 * tick
                if (tick == 30) pose.direction = Vector(1, 0, 0)
                shot.player.teleport(pose)
                if (tick % 8 == 0) shot.fire(tick)
                shot.update(tick)
                val core = shot.active.filter { it.material == Material.LIGHT_BLUE_STAINED_GLASS }
                val current = shot.cast()
                core.first().end(0f).distance(current.at(.0)) shouldBe (0.0 plusOrMinus 1e-5)
                core.last().end(1f).distance(current.at(1.0)) shouldBe (0.0 plusOrMinus 1e-5)
                if (tick >= 30) (core.last().end(1f).x in 25.9..26.0) shouldBe true
                (core.first().origin.distance(current.at(.0)) <= 2.0) shouldBe true
                if (tick == 30) shot.active.all { it.interpolation == 0 } shouldBe true
                (shot.active.size <= 22) shouldBe true
            }
            shot.player.inventory.setItemInMainHand(ItemStack(Material.DIAMOND))
            shot.update(37)
            shot.active.isEmpty() shouldBe true
            shot.runtime.state.contributors.isEmpty() shouldBe true
        }
    }

    test("wall impact spatters persist, disabling particles still leaves the entire packet jet visible") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val shot = Shot(fixture)
            val observer = mockk<Player>(relaxed = true)
            every { observer.world } returns fixture.world
            every { observer.isOnline } returns true
            every { observer.location } returns shot.player.location
            val samples = mutableListOf<Location>()
            every { observer.spawnParticle(Particle.SPLASH, any<Location>(), any(), any(), any(), any(), any<Double>()) } answers {
                samples += secondArg<Location>().clone()
            }
            shot.fire(0, viewers = listOf(observer))
            for (tick in 1..16) shot.update(tick)
            samples.count { it.z in 23.95..24.0 } shouldBe 9
            (samples.size < 30) shouldBe true
            samples.clear()
            shot.fire(17)
            for (tick in 18..31) shot.update(tick)
            samples.isEmpty() shouldBe true
            shot.active.isNotEmpty() shouldBe true
            shot.hose.beforeChunkUnload(shot.player.location.chunk)
            shot.active.isEmpty() shouldBe true
            shot.fire(32)
            fixture.world.getBlockAt(14, 66, 20).type = Material.GLASS
            shot.update(33)
            shot.active.isEmpty() shouldBe true
        }
    }

    test("up, down and either hand keep the nozzle on the same side and below the crosshair") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            for (yaw in listOf(0f, 60f, 145f, -72f)) for (pitch in listOf(-90f, -75f, 0f, 67f, 90f)) {
                val eye = Location(fixture.world, 16.0, 68.2, 16.0, yaw, pitch)
                val right = Location(fixture.world, .0, .0, .0, yaw + 90f, 0f).direction
                val down = eye.clone().apply { this.pitch += 90f }.direction
                for (hand in MainHand.entries) {
                    val nozzle = FarmWaterSpray.nozzle(FarmWaterSpray.start(eye), hand)
                    val offset = nozzle.toVector().subtract(eye.toVector())
                    offset.dot(eye.direction) shouldBe (.45 plusOrMinus 1e-6)
                    offset.dot(down) shouldBe (.24 plusOrMinus 1e-6)
                    offset.dot(right) shouldBe ((if (hand == MainHand.RIGHT) .27 else -.27) plusOrMinus 1e-6)
                }
            }
        }
    }

    test("the final shot drains immediately along the last path, even if an empty hand turns away") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val shot = Shot(fixture)
            shot.runtime.state = shot.runtime.state.copy(phase = FarmPhase.HARVESTING, incidentType = null)
            shot.fire(0, terminal = true)
            shot.hose.clear(shot.runtime.settings.id, keepFinishingShot = true)
            val path = shot.cast()
            shot.player.inventory.clear()
            shot.player.teleport(shot.player.location.apply { yaw = 90f })
            for (tick in 1..5) {
                shot.update(tick)
                val body = shot.active.filter { it.material == Material.LIGHT_BLUE_STAINED_GLASS }
                body.first().end(0f).distance(path.at(tick / 6.0)) shouldBe (0.0 plusOrMinus 1e-5)
                body.last().end(1f).distance(path.at(1.0)) shouldBe (0.0 plusOrMinus 1e-5)
            }
            shot.update(6)
            shot.active.isEmpty() shouldBe true
            shot.fire(7, terminal = true)
            shot.hose.clear(shot.runtime.settings.id)
            shot.active.isEmpty() shouldBe true
            shot.fire(8, terminal = true)
            shot.player.disconnect()
            shot.update(9)
            shot.active.isEmpty() shouldBe true
            shot.hose.cleanup()
            shot.all.all { it.removals == 1 } shouldBe true
        }
    }

    test("water spreads over distance and a close wall never awards a hit on its other side") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val shot = Shot(fixture)
            val player = shot.player
            fixture.world.getBlockAt(14, 66, 18).type = Material.GLASS
            val otherSide = Location(fixture.world, 14.5, 66.6, 19.05)
            val eye = player.eyeLocation
            val spray = FarmWaterSpray.cast(
                FarmWaterSpray.start(eye), eye.direction, player.mainHand, listOf(1 to otherSide),
                shot.runtime.settings.barnFire.copy(sprayHitRadius = 3.2), MockBukkitFarmBlockPassability,
            )
            spray.hits.isEmpty() shouldBe true
            spray.impact shouldBe true
            (spray.at(1.0).z in 17.95..18.0) shouldBe true
            shot.hose.fire(shot.runtime, player, spray, emptyList(), 0, terminal = false)
            val skin = shot.active.filter { it.material == Material.LIGHT_BLUE_STAINED_GLASS }
            skin.first().pose.scale.x.toDouble() shouldBe (.14 plusOrMinus 1e-5)
            (skin.last().pose.scale.x in 0.22f..0.30f) shouldBe true
            skin.last().end(1f).distance(spray.at(1.0)) shouldBe (0.0 plusOrMinus 1e-5)
            eye.direction = Vector(1, 0, 0)
            val far = FarmWaterSpray.cast(
                FarmWaterSpray.start(eye), eye.direction, player.mainHand, emptyList(),
                shot.runtime.settings.barnFire.copy(sprayRange = 32.0), MockBukkitFarmBlockPassability,
            )
            val model = FarmFireHoseModel(far, far.at(.0))
            (model.body().size + model.foam(0).size <= 22) shouldBe true
        }
    }

    test("neither a grazed corner nor a wall between the eye and the muzzle can be skipped") {
        FarmIncidentScenarioFixture.open().use { fixture ->
            val world = fixture.world
            val collision = FarmWaterCollision(MockBukkitFarmBlockPassability)
            val from = Location(world, 10.49, 66.4, 10.48)
            val to = Location(world, 11.45, 66.4, 11.44)
            collision.stop(from, to) shouldBe null
            world.getBlockAt(11, 66, 10).type = Material.STONE
            (requireNotNull(collision.stop(from, to)).x < 11.0) shouldBe true
            val start = Location(world, 15.1, 66.6, 12.5)
            world.getBlockAt(14, 66, 12).type = Material.STONE
            val shot = FarmWaterSpray.cast(start, Vector(0, 0, 1), MainHand.RIGHT,
                listOf(1 to Location(world, 15.1, 66.6, 14.0)), fixture.zone.barnFire, MockBukkitFarmBlockPassability)
            shot.length shouldBe 0.0
            shot.hits.isEmpty() shouldBe true
        }
    }
})

private class Shot(private val fixture: FarmIncidentScenarioFixture) {
    val runtime = fixture.runtime(FarmShiftState(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.BARN_FIRE))
    val player = fixture.paper.addPlayer("Firefighter")
    val all = mutableListOf<Part>()
    val active get() = all.filter { it.removals == 0 }
    val hose = FarmFireHoseVisual(fixture.displays, fixture.port, MockBukkitFarmBlockPassability)

    init {
        player.gameMode = GameMode.SURVIVAL
        player.teleport(Location(fixture.world, 14.5, 65.0, 16.5))
        player.inventory.setItemInMainHand(ItemStack(Material.PAPER))
        fixture.world.getBlockAt(14, 66, 24).type = Material.STONE
        every { fixture.displays.spawnBlock(any(), any()) } answers {
            val part = Part(firstArg<Location>().clone(), secondArg<BlockData>().material)
            all += part
            mockk<PacketBlockDisplay>(relaxed = true) {
                every { transformation = any() } answers { part.pose = firstArg(); part.updates++ }
                every { interpolationDuration = any() } answers { part.interpolation = firstArg() }
                every { teleport(any()) } answers { part.origin = firstArg<Location>().clone() }
                every { remove() } answers { part.removals++ }
            }
        }
    }

    fun cast() = FarmWaterSpray.cast(
        FarmWaterSpray.start(player.eyeLocation), player.eyeLocation.direction, player.mainHand, emptyList(),
        runtime.settings.barnFire, MockBukkitFarmBlockPassability,
    )

    fun fire(tick: Int, viewers: List<Player> = emptyList(), terminal: Boolean = false) =
        hose.fire(runtime, player, cast(), viewers, tick, terminal)

    fun update(tick: Int) = hose.update(listOf(runtime), tick)
}

private class Part(var origin: Location, val material: Material) {
    lateinit var pose: Transformation
    var updates = 0
    var interpolation = 0
    var removals = 0

    fun end(distance: Float): Location {
        val point = Vector3f(.5f, .5f, distance)
        pose.rightRotation.transform(point)
        point.mul(pose.scale)
        pose.leftRotation.transform(point)
        point.add(pose.translation)
        return origin.clone().add(point.x.toDouble(), point.y.toDouble(), point.z.toDouble())
    }
}
