package ru.ruscrafting.farms.paper.farm.care.mole

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import org.bukkit.GameMode
import org.bukkit.entity.Interaction
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.incident.farmEventRouter
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.entity.Rabbit
import ru.arc.dungeons.api.CompassStrip
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.paper.fixtures.FarmMoleScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario
import java.util.concurrent.CompletableFuture
import java.util.UUID

class FarmMoleLifecycleMockBukkitIntegrationTest : FunSpec({
    test("the same burrow marker receives a main-hand use or a non-attackable hit in both game modes") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { fixture ->
            val care = mockk<FarmCareController>(relaxed = true)
            val admin = mockk<FarmWorldAdminService>(relaxed = true)
            val router = farmEventRouter(fixture, fixture.runtime(FarmShiftState()), care = care, worldAdmin = admin)
            val player = fixture.paper.addPlayer("MoleClicker")
            player.teleport(Location(fixture.world, 8.5, 65.0, 8.5))
            val marker = fixture.world.spawn(player.location, Interaction::class.java)
            every { care.ownsMoleMarker(marker) } returns true
            every { care.owns(marker) } returns true
            for (mode in listOf(GameMode.CREATIVE, GameMode.SURVIVAL)) {
                player.gameMode = mode
                val hit = PrePlayerAttackEntityEvent(player, marker, false)
                router.onSeederAttack(hit) shouldBe true
                hit.isCancelled shouldBe true
                val use = PlayerInteractEntityEvent(player, marker, EquipmentSlot.HAND)
                router.onInteractEntityLowest(use)
                router.onInteractEntity(use)
                use.isCancelled shouldBe true
                router.onInteractEntity(PlayerInteractEntityEvent(player, marker, EquipmentSlot.OFF_HAND))
            }
            every { admin.isEditing(player) } returns true
            router.onSeederAttack(PrePlayerAttackEntityEvent(player, marker, false)) shouldBe true
            router.onInteractEntity(PlayerInteractEntityEvent(player, marker, EquipmentSlot.HAND))
            verify(exactly = 2) { care.clickMoleMarker(player, marker) }
            verify(exactly = 2) { care.interact(player, marker) }
        } }
    }

    test("surface burrow entrances are visible across the full field") {
        requiredMockBukkitScenario { FarmMoleScenarioFixture.open(burrowCount = 1).use { fixture ->
            fixture.executeComputeTasks()
            val scene = fixture.prepareAndBuild().single()

            val entrance = fixture.world.entities.filterIsInstance<ItemDisplay>()
                .single { fixture.role(it) == "ENTRANCE" }
            entrance.viewRange shouldBe 3.0f
            val hitbox = fixture.interaction("ENTRANCE", scene.burrowId)
            hitbox.location.y shouldBe scene.surface.y
            (entrance.location.y in hitbox.location.y..hitbox.location.y + hitbox.interactionHeight) shouldBe true
            fixture.interaction("LAIR", scene.burrowId).location.y shouldBe scene.lair.y + .55

            fixture.restoreWorld()
        } }
    }

    test("underground compass follows the current lair and stops after exit completion or cleanup") {
        requiredMockBukkitScenario { FarmMoleScenarioFixture.open(burrowCount = 2).use { fixture ->
            fixture.executeComputeTasks()
            val scenes = fixture.prepareAndBuild().sortedBy(FarmMoleBurrowScene::burrowId)
            val first = fixture.paper.addPlayer("CompassScoutOne")
            val second = fixture.paper.addPlayer("CompassScoutTwo")
            val titles = mutableMapOf<UUID, Component>()
            every { fixture.port.updateBar(any(), any(), any(), any(), any(), any()) } answers {
                val player = firstArg<Player>()
                secondArg<String>() shouldBe "farm-compass:${fixture.runtime.settings.id}"
                titles[player.uniqueId] = thirdArg()
                arg<MutableSet<ActivityBarKey>>(5).add(ActivityBarKey(player.uniqueId, secondArg()))
                Unit
            }
            fun update(): Set<ActivityBarKey> {
                titles.clear()
                return mutableSetOf<ActivityBarKey>().also(fixture.controller::updateGuidance)
            }
            val plain = PlainTextComponentSerializer.plainText()
            fun checkBearing(player: Player, yaw: Float) {
                val title = titles.getValue(player.uniqueId)
                title.children().first() shouldBe CompassStrip.render(yaw, 0.0, "◇", 0xffcf70)
                plain.serialize(title.children().last()) shouldBe "1 м"
            }

            update() shouldBe emptySet()
            fixture.enter(first, scenes[0])
            fixture.enter(second, scenes[1])
            first.teleport(scenes[0].lair.clone().add(0.0, 0.0, -1.0).apply { yaw = 0f })
            second.teleport(scenes[1].lair.clone().add(0.0, 0.0, -1.0).apply { yaw = 90f })
            update().map { it.playerId }.toSet() shouldBe setOf(first.uniqueId, second.uniqueId)
            checkBearing(first, 0f)
            checkBearing(second, 90f)
            titles.clear()
            first.teleport(first.location.apply { yaw = 12f })
            fixture.controller.refreshCompass()
            titles.keys shouldBe setOf(first.uniqueId)
            checkBearing(first, 12f)
            titles.clear()
            fixture.controller.refreshCompass()
            titles shouldBe emptyMap()

            fixture.controller.interact(first, fixture.interaction("EXIT", scenes[0].burrowId)) shouldBe true
            update().map { it.playerId } shouldBe listOf(second.uniqueId)
            fixture.finish(second, scenes[1])
            update() shouldBe emptySet()

            fixture.enter(first, scenes[0])
            update().map { it.playerId } shouldBe listOf(first.uniqueId)
            fixture.controller.cleanup("reload")
            update() shouldBe emptySet()
            titles shouldBe emptyMap()
            fixture.restoreWorld()
        } }
    }

    test("the first bearing follows the tunnel to its bend and survives jumps and mud height") {
        requiredMockBukkitScenario { FarmMoleScenarioFixture.open(burrowCount = 1).use { fixture ->
            val world = fixture.world
            val passage = listOf(0 to 0, 1 to 0, 2 to 0, 3 to 0, 3 to 1, 3 to 2, 3 to 3)
            val records = passage.flatMap { (x, z) ->
                listOf(49, 50, 51).map { y ->
                    FarmMoleBurrowJournalRecord(world.name, "test", 1, x = x, y = y, z = z,
                        originalData = "minecraft:stone", burrowData = if (y == 49) "minecraft:mud" else "minecraft:air",
                        marker = FarmMoleBurrowMarker.NONE, totalRecords = passage.size * 3)
                }
            }
            val start = Location(world, .5, 50.0, .5)
            val corner = Location(world, 3.5, 50.0, .5)
            val lair = Location(world, 3.5, 50.0, 3.5)
            val scene = FarmMoleBurrowScene(world, "test", 1, 0, start, start, lair, records)
            for (offset in listOf(-.125, .0, 1.25)) {
                val at = start.clone().add(0.0, offset, 0.0)
                val distance = scene.pathDistanceToLair(at)
                distance shouldBe 6
                scene.waypointToLair(at, requireNotNull(distance)) shouldBe corner
            }
            scene.waypointToLair(corner, 3) shouldBe lair
            scene.pathDistanceToLair(Location(world, .5, 65.0, .5)) shouldBe null
        } }
    }

    test("crossing the surface boundary on entry keeps a live compass and a committed way back") {
        requiredMockBukkitScenario { FarmMoleScenarioFixture.open(burrowCount = 1).use { fixture ->
            fixture.executeComputeTasks()
            val scene = fixture.prepareAndBuild().single()
            val player = fixture.paper.addPlayer("MoleReturn")
            val updates = mutableListOf<String>()
            every { fixture.port.updateBar(any(), any(), any(), any(), any(), any()) } answers {
                updates += secondArg<String>()
                Unit
            }
            fixture.enter(player, scene)
            updates shouldBe listOf("farm-compass:${fixture.runtime.settings.id}")
            fixture.controller.releasePlayer(player, "left_zone")
            fixture.controller.inside(player) shouldBe true
            fixture.pendingReturn(player) shouldBe true
            fixture.controller.onMove(org.bukkit.event.player.PlayerMoveEvent(player, player.location, scene.surface))
            fixture.controller.inside(player) shouldBe false
            fixture.pendingReturn(player) shouldBe false
            player.teleport(scene.surface)
            fixture.restoreWorld()
        } }
    }

    test("three workers explore independent burrows and exact block recovery closes the event") {
        requiredMockBukkitScenario { FarmMoleScenarioFixture.open().use { fixture ->
            fixture.executeComputeTasks()
            val scenes = fixture.prepareAndBuild().sortedBy(FarmMoleBurrowScene::burrowId)
            val originals = scenes.flatMap(FarmMoleBurrowScene::records).associate { record ->
                Triple(record.x, record.y, record.z) to record.originalData
            }
            val workers = listOf(
                fixture.paper.addPlayer("MoleScoutOne"),
                fixture.paper.addPlayer("MoleScoutTwo"),
                fixture.paper.addPlayer("MoleScoutThree"),
            )

            scenes.map(FarmMoleBurrowScene::burrowId).shouldContainExactlyInAnyOrder(0, 1, 2)
            scenes.map { it.surface.blockX }.toSet() shouldHaveSize 3
            originals.size shouldBeGreaterThanOrEqual 1_000

            val moles = fixture.world.entities.filterIsInstance<Rabbit>().filter(fixture.controller::owns)
            moles.size shouldBeGreaterThanOrEqual scenes.size
            moles.all { it.health == 1.0 } shouldBe true
            moles.mapNotNull(Rabbit::customName).map(PlainTextComponentSerializer.plainText()::serialize).toSet() shouldBe
                setOf("Крот")

            workers.zip(scenes).forEach { (worker, scene) ->
                fixture.enter(worker, scene)
                worker.location.blockY shouldBe scene.start.blockY
            }

            workers.zip(scenes).forEachIndexed { index, (worker, scene) ->
                fixture.finish(worker, scene)
                worker.location.distanceSquared(scene.surface) shouldBe 0.0
                fixture.pendingReturn(worker) shouldBe false
                fixture.runtime.state.careTargets.count { it.complete } shouldBe index + 1
                fixture.runtime.state.phase shouldBe if (index == scenes.lastIndex) FarmPhase.HARVESTING else FarmPhase.CARE
            }

            fixture.runtime.state.contributors.keys.shouldContainExactlyInAnyOrder(workers.map { it.uniqueId })
            fixture.runtime.state.contributors.values.toList().shouldContainExactlyInAnyOrder(1, 1, 1)
            fixture.transitions.count { it.result.accepted } shouldBe 3

            fixture.restoreWorld()
            workers.zip(scenes).forEach { (worker, scene) ->
                worker.location.distanceSquared(scene.surface) shouldBe 0.0
            }
            originals.forEach { (position, blockData) ->
                fixture.currentBlockData(position) shouldBe blockData
            }
            fixture.world.entities.none(fixture.controller::owns) shouldBe true
        } }
    }

    test("finishing one lair immediately returns every explorer in that burrow while another stays active") {
        requiredMockBukkitScenario { FarmMoleScenarioFixture.open(burrowCount = 2).use { fixture ->
            fixture.executeComputeTasks()
            val scenes = fixture.prepareAndBuild().sortedBy(FarmMoleBurrowScene::burrowId)
            val first = fixture.paper.addPlayer("MolePairOne")
            val second = fixture.paper.addPlayer("MolePairTwo")

            fixture.enter(first, scenes[0])
            fixture.enter(second, scenes[0])
            fixture.pendingReturn(first) shouldBe true
            fixture.pendingReturn(second) shouldBe true

            fixture.finish(first, scenes[0])

            first.location.distanceSquared(scenes[0].surface) shouldBe 0.0
            second.location.distanceSquared(scenes[0].surface) shouldBe 0.0
            fixture.pendingReturn(first) shouldBe false
            fixture.pendingReturn(second) shouldBe false
            fixture.runtime.state.phase shouldBe FarmPhase.CARE
            fixture.runtime.state.careTargets.count { it.complete } shouldBe 1
            runCatching { fixture.interaction("ENTRANCE", scenes[0].burrowId) }.isFailure shouldBe true

            fixture.enter(second, scenes[1])
            fixture.finish(second, scenes[1])

            second.location.distanceSquared(scenes[1].surface) shouldBe 0.0
            fixture.pendingReturn(second) shouldBe false
            fixture.runtime.state.phase shouldBe FarmPhase.HARVESTING
            fixture.runtime.state.careTargets.all { it.complete } shouldBe true
            fixture.restoreWorld()
        } }
    }

    test("durable burrow return survives a controller restart and is acknowledged exactly once") {
        requiredMockBukkitScenario { FarmMoleScenarioFixture.open().use { fixture ->
            fixture.executeComputeTasks()
            val scene = fixture.prepareAndBuild().first { it.burrowId == 0 }
            val worker = fixture.paper.addPlayer("RestartedMoleScout")

            fixture.enter(worker, scene)
            fixture.pendingReturn(worker) shouldBe true
            worker.location.blockY shouldBe scene.start.blockY

            fixture.controller.releasePlayer(worker, "player_quit")
            fixture.pendingReturn(worker) shouldBe true
            fixture.restartController().recoverPlayer(worker)

            worker.location.distanceSquared(scene.surface) shouldBe 0.0
            fixture.pendingReturn(worker) shouldBe false

            fixture.controller.recoverPlayer(worker)
            worker.location.distanceSquared(scene.surface) shouldBe 0.0
            fixture.pendingReturn(worker) shouldBe false
            fixture.restoreWorld()
        } }
    }
})

private fun FarmMoleScenarioFixture.executeComputeTasks() {
    every { port.compute<Any?>(any()) } answers {
        runCatching(firstArg<() -> Any?>()).fold(
            { CompletableFuture.completedFuture(it) },
            { CompletableFuture.failedFuture(it) },
        )
    }
}
