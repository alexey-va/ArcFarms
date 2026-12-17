package ru.ruscrafting.farms.paper.farm.harvest.workers

import com.destroystokyo.paper.event.entity.EntityPathfindEvent
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.Ageable
import org.bukkit.damage.DamageSource
import org.bukkit.entity.Entity
import org.bukkit.entity.Mob
import org.bukkit.entity.Villager
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityDropItemEvent
import org.bukkit.event.entity.EntityInteractEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Vector
import org.mockbukkit.mockbukkit.entity.VillagerMock
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmHarvestCropIndex
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.platform.FarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.platform.FarmMobNavigation

class FarmHarvestWorkersMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var farm: WorkerTestFarm

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        farm = WorkerTestFarm(paper)
    }
    afterEach { paper.close() }

    test("two staggered farmers visit separate mature beds, lift produce, unload at the cart and walk back") {
        with(farm) {
            val state = runtime.state
            tick(0)
            val farmer = routes.single().mob
            val start = farmer.location
            farmer.profession shouldBe Villager.Profession.FARMER
            farmer.isPersistent shouldBe false
            farmer.isInvulnerable shouldBe true
            farmer.isCollidable shouldBe false
            farmer.equipment.itemInMainHandDropChance shouldBe 0f
            farmer.equipment.itemInMainHand.type shouldBe Material.WOODEN_HOE
            arrive(routes.single())
            tick(250)
            farmer.location.pitch shouldBe 51f
            tick(1_000)
            farmer.location.pitch shouldBe 18f
            tick(1_750)
            farmer.equipment.itemInMainHand.type shouldBe Material.CARROT
            routes.size shouldBe 2
            val other = routes.last().mob
            (other.uniqueId != farmer.uniqueId) shouldBe true
            (other.villagerType != farmer.villagerType) shouldBe true
            (routes.first().target.distance(routes.last().target) > 2.0) shouldBe true
            tick(2_500)
            val delivery = routes.last()
            delivery.mob shouldBe farmer
            delivery.target.distance(start) shouldBe 0.0
            arrive(delivery)
            tick(2_750)
            farmer.equipment.itemInMainHand.type shouldBe Material.CARROT
            tick(3_500)
            farmer.equipment.itemInMainHand.type shouldBe Material.WOODEN_HOE
            workers.diagnostics("farm") shouldContain "w1=REST/delivered/1"
            tick(6_500)
            routes.count { it.mob == farmer } shouldBe 3
            validWorkers().size shouldBe 2
            soils.forEach { soil ->
                val data = world.getBlockAt(soil.x, soil.y + 1, soil.z).blockData as Ageable
                data.age shouldBe data.maximumAge
            }
            runtime.state shouldBe state
            player.inventory.contents.filterNotNull() shouldBe emptyList()
        }
    }

    test("a player harvesting during the gesture wins and the workers disappear on empty audience or phase change") {
        with(farm) {
            tick(0)
            val mob = routes.single().mob
            arrive(routes.single())
            tick(250)
            tick(1_000)
            soils.forEach { soil ->
                val crop = world.getBlockAt(soil.x, soil.y + 1, soil.z)
                crop.blockData = (crop.blockData as Ageable).also { it.age = 0 }
            }
            tick(1_750)
            mob.equipment.itemInMainHand.type shouldBe Material.WOODEN_HOE
            workers.diagnostics("farm") shouldContain "picked_by_player"
            workers.tick(runtime, emptyList(), 1_751L)
            validWorkers() shouldBe emptyList()
            workers.diagnostics("farm") shouldBe "inactive"
            soils.forEach { plant(it) }
            tick(2_000)
            validWorkers().size shouldBe 1
            runtime.state = runtime.state.copy(phase = FarmPhase.INCIDENT)
            tick(2_001)
            validWorkers() shouldBe emptyList()
        }
    }

    test("an unavailable path backs off and an accepted but stationary path times out without a false harvest") {
        with(farm) {
            pathAccepted = false
            tick(0)
            val first = routes.single().mob
            tick(250)
            tick(500)
            routes.size shouldBe 1
            workers.diagnostics("farm") shouldContain "no_field_path"
            pathAccepted = true
            tick(1_500)
            tick(2_500)
            tick(5_000)
            workers.diagnostics("farm") shouldContain "bed_unreachable"
            first.equipment.itemInMainHand.type shouldBe Material.WOODEN_HOE
            tick(6_500)
            workers.diagnostics("farm") shouldContain "w1=TO_BED"
            validWorkers().size shouldBe 2
            first.isValid shouldBe true
        }
    }

    for (accepted in listOf(false, true)) {
        val fault = if (accepted) "stalled" else "rejected"
        test("three consecutive $fault field trips retire each farmer and pause navigation until a fresh attempt") {
            with(farm) {
                pathAccepted = accepted
                tick(0)
                val first = routes.single().mob
                val retiredAt = if (accepted) 13_500L else 3_000L
                for (time in 250L until retiredAt step 250L) tick(time)
                first.isValid shouldBe true
                tick(retiredAt)
                first.isValid shouldBe false
                tick(retiredAt + 1_500L)
                validWorkers() shouldBe emptyList()
                val attempts = routes.size
                pathAccepted = true
                tick(retiredAt + 14_999L)
                routes.size shouldBe attempts
                validWorkers() shouldBe emptyList()
                tick(retiredAt + 15_000L)
                val replacement = validWorkers().single()
                (replacement.uniqueId != first.uniqueId) shouldBe true
                arrive(routes.last())
                tick(retiredAt + 15_250L)
                workers.diagnostics("farm") shouldContain "w1=CUT/ok/0"
            }
        }
    }

    test("a real field arrival resets failed trips for that farmer") {
        with(farm) {
            pathAccepted = false
            tick(0)
            val farmer = routes.single().mob
            tick(1_500)
            pathAccepted = true
            tick(3_000)
            arrive(routes.last { it.mob == farmer })
            tick(3_250)
            tick(4_000)
            tick(4_750)
            tick(5_500)
            arrive(routes.last { it.mob == farmer })
            tick(5_750)
            tick(6_500)
            pathAccepted = false
            tick(9_500)
            workers.diagnostics("farm") shouldContain "w1=REST/no_field_path/1"
            farmer.isValid shouldBe true
        }
    }

    test("an inaccessible cart approach is replaced once without hiding the bundle or counting an early delivery") {
        with(farm) {
            tick(0)
            val farmer = routes.single().mob
            arrive(routes.single())
            tick(250)
            tick(1_000)
            tick(1_750)
            rejectNextPath = true
            tick(2_500)
            val rejected = routes[routes.lastIndex - 1]
            val alternative = routes.last()
            rejected.mob shouldBe farmer
            alternative.mob shouldBe farmer
            (alternative.target.distanceSquared(rejected.target) > 1.0) shouldBe true
            farmer.equipment.itemInMainHand.type shouldBe Material.CARROT
            workers.diagnostics("farm") shouldContain "w1=TO_CART/ok/0"
            arrive(alternative)
            tick(2_750)
            tick(3_500)
            workers.diagnostics("farm") shouldContain "w1=REST/delivered/1"
        }
    }

    test("a newly spawned villager gets a physics tick before navigation and a floating one is retired") {
        with(farm) {
            spawnGrounded = false
            tick(0)
            val farmer = validWorkers().single() as VillagerMock
            farmer.hasAI() shouldBe true
            routes shouldBe emptyList()
            farmer.setOnGround(true)
            tick(250)
            routes.single().mob shouldBe farmer
            tick(1_500)
            val floating = validWorkers().single { it != farmer }
            tick(5_000)
            floating.isValid shouldBe false
            workers.diagnostics("farm") shouldContain "no_footing"
        }
    }

    test("the current saved wheat patch supplies both workers while the permanent index is empty") {
        with(farm) {
            soils = emptySet()
            cart = FarmPointPosition("farm", 114.5, -60.0, 0.5)
            runtime.region = CuboidActivityRegion(world, "farm", CuboidBounds(96, -64, -16, 128, -40, 16))
            for (x in 6..7) for (z in -1..0) world.getChunkAt(x, z).load()
            for (x in 98..117) for (z in -6..6) {
                world.getBlockAt(x, -61, z).type = Material.DIRT
                world.getBlockAt(x, -60, z).type = Material.AIR
                world.getBlockAt(x, -59, z).type = Material.AIR
            }
            val patch = buildList {
                for (x in 99..109) for (z in -5..5) {
                    if ((x == 106 && z in -1..2) || (x >= 107 && z in -2..3)) continue
                    val soil = FarmPlotPosition("farm", x, -61, z)
                    world.getBlockAt(x, -61, z).type = Material.FARMLAND
                    val crop = world.getBlockAt(x, -60, z)
                    crop.type = Material.WHEAT
                    crop.blockData = (crop.blockData as Ageable).also { it.age = 7 }
                    add(soil)
                }
            }
            patch.size shouldBe 99
            val order = FarmOrder("bakery_supply", mapOf("WHEAT" to 1_280))
            runtime.orders = mapOf(order.id to order)
            runtime.state = runtime.state.copy(
                orderId = order.id, preparationPatch = patch, preparationReleased = true,
                preparationCrop = "WHEAT", progress = mapOf("WHEAT" to 127),
            )
            player.teleport(Location(world, 110.5, -60.0, 2.5))
            tick(0)
            val farmer = routes.single().mob
            arrive(routes.single())
            tick(250)
            tick(1_000)
            tick(1_750)
            farmer.equipment.itemInMainHand.type shouldBe Material.WHEAT
            validWorkers().size shouldBe 2
            tick(2_500)
            arrive(routes.last { it.mob == farmer })
            tick(2_750)
            tick(3_500)
            workers.diagnostics("farm") shouldContain "w1=REST/delivered/1"
            runtime.state.progress shouldBe mapOf("WHEAT" to 127)
        }
    }

    test("the patch cursor stays bounded, accepts a partially indexed shift and rechecks replaced plots") {
        with(farm) {
            val ripe = soils.first()
            val dormant = FarmPlotPosition("farm", 18, 64, 5)
            world.getChunkAt(1, 0).load()
            plant(dormant)
            world.getChunkAt(1, 0).unload() shouldBe true
            val outside = (1..400).map { FarmPlotPosition("farm", 100 + it, 64, 7) }
            soils = setOf(dormant)
            runtime.state = runtime.state.copy(preparationPatch = outside + dormant + ripe, preparationReleased = true)
            tick(0)
            tick(500)
            routes shouldBe emptyList()
            tick(1_000)
            arrive(routes.single())
            world.isChunkLoaded(1, 0) shouldBe false
            runtime.state = runtime.state.copy(preparationPatch = listOf(dormant))
            tick(1_250)
            workers.diagnostics("farm") shouldContain "picked_by_player"
            world.isChunkLoaded(1, 0) shouldBe false
        }
    }

    test("a bounded cursor passes inaccessible plots, never loads chunks and sees a replacement topology") {
        with(farm) {
            val loaded = soils
            val missing = world.getChunkAt(1, 0)
            missing.load()
            val dormant = FarmPlotPosition(world.name, 18, 64, 5)
            plant(dormant)
            missing.unload() shouldBe true
            val far = (1..400).map { FarmPlotPosition(world.name, 100 + it, 64, 7) }
            soils = (far + dormant + loaded).toSet()
            tick(0)
            tick(500)
            routes.size shouldBe 0
            tick(1_000)
            routes.size shouldBe 1
            world.isChunkLoaded(1, 0) shouldBe false
            soils = emptySet()
            arrive(routes.single())
            tick(1_250)
            workers.diagnostics("farm") shouldContain "picked_by_player"
            workers.cleanup()
            tick(1_500)
            validWorkers() shouldBe emptyList()
        }
    }

    test("tagged farmers alone reject native routes, crop damage, combat, all trades, pickup and loot") {
        with(farm) {
            tick(0)
            val worker = routes.single().mob
            val normal = world.spawn(worker.location, Villager::class.java)
            val soil = world.getBlockAt(13, 64, 5)
            val gift = world.dropItem(worker.location, ItemStack(Material.APPLE))
            val source = mockk<DamageSource>(relaxed = true)
            for (mob in listOf(worker, normal)) {
                val protected = mob == worker
                for (mode in listOf(GameMode.SURVIVAL, GameMode.CREATIVE)) {
                    player.gameMode = mode
                    PlayerInteractEntityEvent(player, mob).callEvent() shouldBe !protected
                    PlayerInteractAtEntityEvent(player, mob, Vector()).callEvent() shouldBe !protected
                    EntityDamageEvent(mob, EntityDamageEvent.DamageCause.ENTITY_ATTACK, source, 1.0).callEvent() shouldBe !protected
                }
                EntityPathfindEvent(mob, player.location, null).callEvent() shouldBe !protected
                EntityChangeBlockEvent(mob, soil, Material.DIRT.createBlockData()).callEvent() shouldBe !protected
                EntityInteractEvent(mob, soil).callEvent() shouldBe !protected
                EntityPickupItemEvent(mob, gift, 0).callEvent() shouldBe !protected
                EntityDropItemEvent(mob, gift).callEvent() shouldBe !protected
                val death = EntityDeathEvent(mob, source, mutableListOf(ItemStack(Material.CARROT)), 3)
                death.callEvent()
                death.drops.size shouldBe if (protected) 0 else 1
                death.droppedExp shouldBe if (protected) 0 else 3
            }
            gift.isValid shouldBe true
        }
    }

    test("unload, stale entity reconciliation, shift replacement and shutdown retire only the owned generation") {
        with(farm) {
            tick(0)
            val first = routes.single().mob
            val normal = world.spawn(first.location, Villager::class.java)
            workers.onChunkLoad(world.getChunkAt(0, 0))
            first.isValid shouldBe true
            workers.onChunkUnload(world.getChunkAt(0, 0))
            first.isValid shouldBe false
            tick(250)
            val second = validWorkers().single()
            runtime.state = runtime.state.copy(sequence = 8L)
            tick(500)
            second.isValid shouldBe false
            val replacement = validWorkers().single()
            createWorkers().removeOrphans(listOf(replacement, normal))
            replacement.isValid shouldBe false
            normal.isValid shouldBe true
            workers.cleanup()
            validWorkers() shouldBe emptyList()
            normal.isValid shouldBe true
        }
    }
})

private data class TestRoute(val mob: Villager, val target: Location)

private class WorkerTestFarm(paper: MockBukkitTestRuntime) {
    val world = WorldMock(Material.GRASS_BLOCK, -64, 320, 4).apply { name = "farm" }.also(paper.server::addWorld)
    val player = paper.addPlayer("Visitor")
    private val plugin = paper.createSimplePlugin("FarmWorkers")
    private val order = FarmOrder("order", mapOf("CARROTS" to 12))
    private val config = mockk<ArcFarmsConfig> {
        every { particles } returns false
        every { sounds } returns false
    }
    val runtime = FarmRuntime(
        settings = mockk<FarmZoneSettings> {
            every { id } returns "farm"
            every { crops } returns setOf("CARROTS", "WHEAT")
        },
        region = CuboidActivityRegion(world, "farm", CuboidBounds(0, 0, 0, 31, 128, 31)),
        orders = mapOf(order.id to order),
        orderList = listOf(order),
        rules = FarmRules(listOf(50), 1, 1_000L),
        state = FarmShiftState(phase = FarmPhase.HARVESTING, orderId = order.id, sequence = 7L),
    )
    var soils: Set<FarmPlotPosition> = setOf(FarmPlotPosition("farm", 13, 64, 5), FarmPlotPosition("farm", 12, 64, 12))
    var spawnGrounded = true
    var pathAccepted = true
    var rejectNextPath = false
    val routes = mutableListOf<TestRoute>()
    var cart = FarmPointPosition("farm", 6.5, 65.0, 7.5)
    val workers = createWorkers()

    init {
        world.getChunkAt(0, 0).load()
        for (x in 0..15) for (z in 0..15) world.getBlockAt(x, 64, z).type = Material.DIRT
        soils.forEach(::plant)
        player.teleport(Location(world, 6.5, 65.0, 9.5))
        paper.server.pluginManager.registerEvents(FarmHarvestWorkerProtection(workers), plugin)
    }

    fun createWorkers() = FarmHarvestWorkers(
        plugin = plugin,
        index = object : FarmHarvestCropIndex {
            override fun beds(zoneId: String) = soils
            override fun fixedCrops(zoneId: String) = emptySet<FarmPlotPosition>()
        },
        points = FarmPointProvider { _, _ -> cart },
        mobNavigation = object : FarmMobNavigation {
            override fun moveTo(mob: Mob, target: Entity, speed: Double) = error("No chasing entities")
            override fun moveTo(mob: Mob, target: Location, speed: Double): Boolean {
                EntityPathfindEvent(mob, target, null).callEvent() shouldBe true
                routes += TestRoute(mob as Villager, target)
                if (rejectNextPath) {
                    rejectNextPath = false
                    return false
                }
                return pathAccepted
            }
        },
        mobDespawns = FarmMobDespawnPolicy { _, _ -> },
        passability = FarmBlockPassability { it.type.isAir || it.type == Material.CARROTS || it.type == Material.WHEAT },
        settings = { config },
        debug = ArcFarmsDebug({ false }) {},
        // MockBukkit has no native pathfinder or setCanPickupItems. Tests feed actual arrival positions explicitly.
        control = object : FarmHarvestWorkerControl {
            override fun prepare(mob: Villager) = (mob as VillagerMock).setOnGround(spawnGrounded)
            override fun stop(mob: Villager) = Unit
        },
    )

    fun plant(soil: FarmPlotPosition) {
        world.getBlockAt(soil.x, soil.y, soil.z).type = Material.FARMLAND
        val crop = world.getBlockAt(soil.x, soil.y + 1, soil.z)
        crop.type = Material.CARROTS
        crop.blockData = (crop.blockData as Ageable).also { it.age = it.maximumAge }
    }

    fun arrive(route: TestRoute) = (route.mob as VillagerMock).setLocation(route.target)
    fun validWorkers() = world.entities.filterIsInstance<Villager>().filter { it.isValid && workers.owns(it) }
    fun tick(now: Long) = workers.tick(runtime, listOf(player), now)
}
