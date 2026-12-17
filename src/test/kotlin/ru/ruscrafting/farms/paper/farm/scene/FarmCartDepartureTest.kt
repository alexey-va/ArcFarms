package ru.ruscrafting.farms.paper.farm.scene

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.inventory.ItemStack
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmItemDisplayTransform
import ru.ruscrafting.farms.domain.FarmCustomerType
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmContractSceneManager
import ru.ruscrafting.farms.paper.FarmContractSceneRole
import ru.ruscrafting.farms.paper.FarmContractSceneSpec
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmTextDisplays
import kotlin.math.abs

class FarmCartDepartureTest : FunSpec({
    test("four parcels advance with the wheels, then shrink to the tread without clipping through it") {
        val model = FarmCartDepartureModel
        val parts = model.parts(Material.WHEAT, 4)
        parts.count { it.material == Material.HAY_BLOCK } shouldBe 4
        model.parts(Material.CARROT, 4).count { it.material == Material.BARREL } shouldBe 4
        val wheel = parts.first { it.rolling }
        val start = model.pose(0, 3.25)
        val middle = model.pose(20, 3.25)
        val end = model.pose(model.END, 3.25)
        model.pose(4, 3.25) shouldBe start
        (middle.advance in .9f..1.35f && middle.size == 1f) shouldBe true
        (end.advance == 3.25f && end.size < .03f) shouldBe true
        (wheel.transform(start).leftRotation != wheel.transform(middle).leftRotation) shouldBe true
        for (tick in 0..model.END step model.STEP) {
            val pose = model.pose(tick, 3.25)
            val points = parts.flatMap { it.transform(pose).corners() }
            points.all {
                abs(it.x) <= model.HALF_WIDTH && it.y in -.00001f..1.999f &&
                    it.z - pose.advance in -model.REAR..model.FRONT
            } shouldBe true
            points.filter { it.y < .00001f }.map { it.x > 0 }.toSet() shouldBe setOf(true, false)
            parts.filter { it.material == Material.HAY_BLOCK }.forEach {
                (abs(it.transform(pose).translation.z - pose.advance - it.transform(start).translation.z * pose.size) < .0001f) shouldBe true
            }
        }
    }

    test("only a full collision top supports rolling, even when a lower step is clear above") {
        val block = mockk<Block>()
        fun testBox(width: Double, height: Double, track: Boolean): Boolean {
            every { block.collisionShape } returns mockk {
                every { boundingBoxes } returns listOf(BoundingBox(0.0, 0.0, 0.0, width, height, 1.0))
            }
            return PaperFarmCartFloor.clear(block, track)
        }
        testBox(1.0, 1.0, true) shouldBe true
        testBox(.5, 1.0, true) shouldBe false
        testBox(1.0, .9375, true) shouldBe false
        testBox(1.0, .9375, false) shouldBe true
        testBox(.2, 1.5, false) shouldBe false
    }

    test("route stays on the loaded road and rechecks the full swept volume if a frame was missed") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val yard = TestYard(paper)
            val path = requireNotNull(FarmCartPath.plan(yard.region, yard.spec.cartLocation, yard.floor))
            path.direction shouldBe BlockFace.WEST
            path.distance shouldBe 3.25
            path.origin.y shouldBe 49.0
            yard.world.getBlockAt(201, 50, 457).type = Material.STONE
            path.clear(0.0, path.distance) shouldBe false
            yard.world.getBlockAt(201, 50, 457).type = Material.AIR
            yard.world.getBlockAt(201, 48, 455).type = Material.DIRT_PATH
            path.clear(0.0, path.distance) shouldBe false
            val edge = Location(yard.world, 207.8, 49.0, 456.5)
            FarmCartPath.plan(yard.region, edge, yard.floor) shouldBe null
            yard.world.isChunkLoaded(13, 28) shouldBe false
            val narrow = CuboidActivityRegion(yard.world, "edge", CuboidBounds(203, 48, 456, 204, 51, 457))
            FarmCartPath.plan(narrow, yard.spec.cartLocation, yard.floor) shouldBe null
        } finally {
            paper.close()
        }
    }

    test("hidden food cart departs once with no hitbox, cooldown never replays it and a new order starts empty") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val yard = TestYard(paper)
            val manager = yard.manager
            val hidden = yard.spec.copy(hiddenRoles = FarmContractSceneRole.entries.toSet())
            manager.ensure(hidden)
            manager.depart(hidden, yard.region, 100, false, false)
            val count = yard.spawned
            (count in 16..30) shouldBe true
            manager.depart(hidden, yard.region, 101, false, false)
            manager.onChunkLoad(yard.world.getChunkAt(12, 28))
            manager.ensure(hidden)
            manager.updateDepartures(117)
            yard.spawned shouldBe count
            (yard.frames > count) shouldBe true
            yard.removed shouldBe 0
            yard.world.entities.filter(manager::owns) shouldBe emptyList()
            manager.updateDepartures(141)
            manager.depart(hidden, yard.region, 142, false, false)
            yard.removed shouldBe count
            yard.spawned shouldBe count
            manager.cleanupLoaded("reload")
            manager.ensure(hidden)
            manager.updateDepartures(158)
            yard.spawned shouldBe count
            manager.ensure(yard.spec.copy(sequence = 32, loadCount = 0))
            yard.world.entities.mapNotNull(manager::metadata).map { it.role }.toSet() shouldBe
                setOf(FarmContractSceneRole.CART, FarmContractSceneRole.CART_INTERACTION)
            manager.depart(hidden, yard.region, 159, false, false)
            yard.spawned shouldBe count
            manager.cleanupLoaded("shutdown")
        } finally {
            paper.close()
        }
    }

    test("interruption, a new order and a partial render failure each retire every display") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val yard = TestYard(paper)
            val manager = yard.manager
            val spec = yard.spec
            manager.ensure(spec)
            manager.depart(spec, yard.region, 10, false, false)
            yard.world.entities.filter(manager::owns) shouldBe emptyList()
            yard.world.getBlockAt(203, 49, 456).type = Material.STONE
            manager.updateDepartures(12)
            yard.removed shouldBe yard.spawned
            yard.world.getBlockAt(203, 49, 456).type = Material.AIR
            manager.clearZone(spec.zoneId, "reset")
            manager.depart(spec, yard.region, 20, false, false)
            (yard.spawned > yard.removed) shouldBe true
            val next = spec.copy(sequence = 32, loadCount = 0)
            manager.ensure(next)
            yard.removed shouldBe yard.spawned
            yard.failAt = yard.spawned + 2
            manager.depart(next.copy(loadCount = 4), yard.region, 40, false, false)
            yard.spawned shouldBe yard.failAt
            yard.removed shouldBe yard.spawned
            manager.cleanupLoaded("shutdown")
            yard.removed shouldBe yard.spawned
        } finally {
            paper.close()
        }
    }
})

private fun Transformation.corners() = buildList {
    for (x in 0..1) for (y in 0..1) for (z in 0..1) {
        add(leftRotation.transform(Vector3f(x.toFloat(), y.toFloat(), z.toFloat()).mul(scale)).add(translation))
    }
}

/** Full tread strip and thin dirt path at its west end, from the sp11 yard. MockBukkit lacks collision shapes. */
private class TestYard(paper: MockBukkitTestRuntime) {
    val world = paper.server.addSimpleWorld("sp11")
    val region = CuboidActivityRegion(world, "farm", CuboidBounds(109, -64, 363, 298, 139, 575))
    val floor = FarmCartFloor { block, track -> !track || block.type == Material.PACKED_MUD }
    val spec = FarmContractSceneSpec(
        zoneId = "farm", sequence = 31, customerType = FarmCustomerType.BAKER,
        cartLocation = Location(world, 203.68, 49.81, 456.28, -154.84f, 0f),
        customerLocation = Location(world, 202.0, 49.0, 457.0),
        cartItem = ItemStack(Material.MINECART), cartDisplayTransform = FarmItemDisplayTransform.GROUND,
        cartScale = 1f, loadItem = ItemStack(Material.WHEAT), loadCount = 4, loadYOffset = .5,
        loadScale = 1f, viewRange = 1f, customerLabel = Component.empty(),
        hiddenRoles = setOf(FarmContractSceneRole.CUSTOMER, FarmContractSceneRole.CUSTOMER_LABEL),
    )
    var spawned = 0
    var frames = 0
    var removed = 0
    var failAt = -1
    val manager: FarmContractSceneManager

    init {
        world.getChunkAt(12, 28).load()
        for (x in 200..204) for (z in 455..457) world.getBlockAt(x, 48, z).type = Material.PACKED_MUD
        world.getBlockAt(199, 48, 455).type = Material.DIRT_PATH
        val renderer = mockk<PaperPacketDisplays>()
        every { renderer.spawnBlock(any(), any()) } answers {
            check(spawned != failAt) { "Simulated spawn interruption" }
            spawned++
            mockk<PacketBlockDisplay>(relaxed = true) {
                every { transformation = any() } answers { frames++; Unit }
                every { remove() } answers { removed++; Unit }
            }
        }
        manager = FarmContractSceneManager(
            paper.createSimplePlugin("FarmCartDeparture"), ArcFarmsDebug({ true }) {}, MockBukkitFarmTextDisplays, renderer, floor,
        )
    }
}
