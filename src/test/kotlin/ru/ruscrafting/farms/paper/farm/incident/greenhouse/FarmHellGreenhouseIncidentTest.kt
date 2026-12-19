package ru.ruscrafting.farms.paper.farm.incident.greenhouse

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Interaction
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.persistence.PersistentDataType
import ru.arc.core.TestTaskScheduler
import ru.ruscrafting.farms.domain.*
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.care.mole.FarmMoleBurrowWorld
import ru.ruscrafting.farms.paper.farm.expedition.FarmUndergroundVariant
import ru.ruscrafting.farms.paper.fixtures.*
import ru.ruscrafting.farms.persistence.FarmBurrowReturnRepository
import java.util.concurrent.CompletableFuture

class FarmHellGreenhouseIncidentTest : FunSpec({
    test("cleanup after lifecycle cancellation is repeatable and never starts a new room restoration") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val supervisor = RuntimeTaskSupervisor(TestTaskScheduler()).apply { activate() }
            every { f.port.lifecycleToken() } answers { supervisor.token() }
            val rooms = FarmMoleBurrowWorld(f.plugin, ArcFarmsDebug({ false }) {},
                MockBukkitMoleBurrowChunkRetention(), MockBukkitFarmBlockDataDecoder, "farm_greenhouse", f.port)
            val beds = mockk<FarmIncidentBedProvider>()
            every { beds.discoverAsync(any(), any()) } returns CompletableFuture()
            val owner = FarmHellGreenhouseIncident(f.plugin, { f.settings }, f.locale, f.port, f.port, f.port,
                beds, FarmTransitionSink { _, _, _ -> },
                FarmBlockLedger(f.plugin), MockBukkitFarmTextDisplays, rooms, f.port,
                displays = f.displays, viewerParticles = mockk(relaxed = true))
            val runtime = f.runtime(FarmShiftState(phase = FarmPhase.INCIDENT,
                incidentType = FarmIncidentType.HELL_GREENHOUSE, sequence = 4, orderId = "bakery_supply"))
            owner.processBlocks(listOf(runtime), 1)
            val pending = owner.initializeAsync(runtime)
            pending.isDone shouldBe false
            var advanced = false
            pending.thenAccept { advanced = true }
            supervisor.cancelAll()
            repeat(2) { owner.cleanup() }
            pending.isCancelled shouldBe true
            advanced shouldBe false
            verify(exactly = 1) { f.port.lifecycleToken() } // The initial placement only.

            // A normal incident transition still requires a live task scope.
            val inactive = shouldThrow<IllegalStateException> { supervisor.token() }
            every { f.port.lifecycleToken() } throws inactive
            (shouldThrow<IllegalStateException> { owner.clear(runtime) } === inactive) shouldBe true
        } }
    }

    fun underground(shutdown: Boolean) {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val runtime = f.runtime(FarmShiftState(phase = FarmPhase.INCIDENT,
                incidentType = FarmIncidentType.HELL_GREENHOUSE, sequence = 4, orderId = "bakery_supply"))
            runtime.settings = runtime.settings.copy(moleBurrow = runtime.settings.moleBurrow.copy(minDepth = 10, maxDepth = 10))
            for (x in 16..32) for (z in 16..32) for (y in 50..64) f.world.getBlockAt(x, y, z).type = Material.STONE
            val token = RuntimeTaskSupervisor(TestTaskScheduler()).apply { activate() }.token()
            every { f.port.lifecycleToken() } returns token
            every { f.port.runSync(any(), any()) } answers { secondArg<() -> Unit>()(); true }
            fun newRooms() = FarmMoleBurrowWorld(f.plugin, ArcFarmsDebug({ false }) {},
                MockBukkitMoleBurrowChunkRetention(), MockBukkitFarmBlockDataDecoder, "farm_greenhouse")
            val rooms = spyk(newRooms())
            val visuals = mockk<ru.ruscrafting.farms.config.ArcFarmsConfig> {
                every { particles } returns false
                every { sounds } returns false
            }
            val owner = FarmHellGreenhouseIncident(f.plugin, { visuals }, f.locale,
                f.port, f.port, f.port, FarmIncidentBedProvider { setOf(FarmPlotPosition(f.world.name, 24, 64, 24)) },
                FarmTransitionSink { target, result, _ -> target.state = result.state }, FarmBlockLedger(f.plugin),
                MockBukkitFarmTextDisplays, rooms, f.port,
                displays = f.displays,
                viewerParticles = io.mockk.mockk(relaxed = true),
            )
            val player = f.paper.addPlayer("GreenhouseExplorer")
            player.gameMode = GameMode.SURVIVAL
            player.teleport(Location(f.world, 24.5, 65.0, 24.5))
            player.inventory.heldItemSlot = 4
            owner.initialize(runtime) shouldBe true
            runtime.state.hellGreenhouse!!.entrance!!.y shouldBe 65.05
            runtime.state.hellGreenhouse!!.points.first().y shouldBe 55.0
            owner.update(runtime)
            f.world.entities.filterIsInstance<Interaction>().any { owner.identity(it)?.role == HellGreenhouseRole.ENTRANCE } shouldBe true
            repeat(6) { owner.processBlocks(listOf(runtime), 1000) }
            owner.update(runtime)
            val entrance = f.world.entities.filterIsInstance<Interaction>().single { owner.identity(it)?.role == HellGreenhouseRole.ENTRANCE }
            owner.interact(PlayerInteractEntityEvent(player, entrance, EquipmentSlot.HAND), listOf(runtime)) shouldBe true
            player.location.y shouldBe 55.05
            player.inventory.heldItemSlot shouldBe 4
            owner.retains(player) shouldBe true
            val crop = runtime.state.hellGreenhouse!!.points.first()
            player.teleport(Location(f.world, crop.x + 3.0, crop.y, crop.z))
            owner.update(runtime)
            fun interact(role: HellGreenhouseRole) {
                val target = f.world.entities.filterIsInstance<Interaction>().single {
                    owner.identity(it)?.let { id -> id.role == role && id.index == 0 } == true
                }
                // Use the walkable center-side approach to the actual target.
                player.teleport(Location(f.world, crop.x + 3.0, crop.y, crop.z))
                owner.interact(PlayerInteractEntityEvent(player, target, EquipmentSlot.HAND), listOf(runtime)) shouldBe true
            }
            interact(HellGreenhouseRole.CROP)
            runtime.state.incidentProgress shouldBe 0
            interact(HellGreenhouseRole.VALVE)
            repeat(200) { owner.update(runtime) }
            runtime.state.hellGreenhouse!!.plots.first().growthSeconds shouldBe 8
            interact(HellGreenhouseRole.CROP)
            runtime.state.incidentProgress shouldBe 0
            interact(HellGreenhouseRole.VALVE)
            repeat(40) { owner.update(runtime) }
            interact(HellGreenhouseRole.CROP)
            runtime.state.incidentProgress shouldBe 1
            player.inventory.heldItemSlot shouldBe 4
            interact(HellGreenhouseRole.CROP)
            runtime.state.incidentProgress shouldBe 1
            val block = f.world.getBlockAt(24, 55, 24)
            val key = NamespacedKey(f.plugin, "farm_greenhouse_v1")
            fun journal() = block.chunk.persistentDataContainer.get(key, PersistentDataType.BYTE_ARRAY)
            val originalJournal = requireNotNull(journal()).clone()
            (block.type != Material.STONE) shouldBe true
            val returns = FarmBurrowReturnRepository(f.plugin.dataFolder.toPath(), FarmUndergroundVariant.HELL_RIFT.returnDirectory)
            if (shutdown) {
                val receipt = requireNotNull(returns.load(player.uniqueId))
                var blocked = true
                f.paper.server.pluginManager.registerEvents(object : Listener {
                    @EventHandler
                    fun onTeleport(event: PlayerTeleportEvent) {
                        if (blocked && event.player == player) event.isCancelled = true
                    }
                }, f.plugin)
                owner.cleanup()
                owner.retains(player) shouldBe true
                returns.load(player.uniqueId) shouldBe receipt
                requireNotNull(journal()).contentEquals(originalJournal) shouldBe true
                blocked = false
            }
            repeat(2) { if (shutdown) owner.cleanup() else owner.clear(runtime) }
            verify(exactly = if (shutdown) 0 else 1) { rooms.beginRestore(f.world, runtime.settings.id, 4L) }
            player.location.y shouldBe 65.0
            owner.retains(player) shouldBe false
            returns.load(player.uniqueId) shouldBe null
            if (shutdown) {
                requireNotNull(journal()).contentEquals(originalJournal) shouldBe true
                val restarted = newRooms()
                restarted.reconcileLoaded { _, _ -> false }
                repeat(6) { restarted.process(1000) { true } }
                restarted.clearQueues()
            } else {
                repeat(6) { owner.processBlocks(listOf(runtime), 1000) }
            }
            block.type shouldBe Material.STONE
            journal() shouldBe null
            owner.cleanup()
        } }
    }

    test("underground entry preserves hands and returns players before restoring the room") {
        underground(shutdown = false)
    }

    test("shutdown retries blocked evacuation and a fresh owner restores the intact room journal") {
        underground(shutdown = true)
    }

    test("legacy surface greenhouse becomes a plantation without losing progress") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val points = listOf(-2, 2).flatMap { x -> listOf(-3, -1, 1, 3).map { z ->
                FarmPointPosition(f.world.name, 24.5 + x, 65.0, 24.5 + z)
            } }
            val runtime = f.runtime(FarmShiftState(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.HELL_GREENHOUSE,
                sequence = 5, incidentProgress = 1, incidentRequired = 4,
                hellGreenhouse = FarmHellGreenhouseState(points, harvested = setOf(0), cooled = 1)))
            runtime.settings = runtime.settings.copy(moleBurrow = runtime.settings.moleBurrow.copy(minDepth = 10, maxDepth = 10))
            for (x in 16..32) for (z in 16..32) for (y in 50..64) f.world.getBlockAt(x, y, z).type = Material.STONE
            val rooms = FarmMoleBurrowWorld(f.plugin, ArcFarmsDebug({ false }) {},
                MockBukkitMoleBurrowChunkRetention(), MockBukkitFarmBlockDataDecoder, "farm_greenhouse")
            val owner = FarmHellGreenhouseIncident(f.plugin, { f.settings }, f.locale, f.port, f.port, f.port,
                FarmIncidentBedProvider { setOf(FarmPlotPosition(f.world.name, 24, 64, 24)) }, FarmTransitionSink { target, result, _ -> target.state = result.state },
                FarmBlockLedger(f.plugin), MockBukkitFarmTextDisplays, rooms, f.port,
                displays = f.displays,
                viewerParticles = io.mockk.mockk(relaxed = true),
            )
            owner.initialize(runtime) shouldBe true
            runtime.state.incidentProgress shouldBe 1
            runtime.state.hellGreenhouse!!.cooled shouldBe 1
            runtime.state.hellGreenhouse!!.points.first().y shouldBe 55.0
            runtime.state.hellGreenhouse!!.entrance!!.y shouldBe 65.05
            owner.initialize(runtime) shouldBe true
            runtime.state.hellGreenhouse!!.points.first().y shouldBe 55.0
            val quota = runtime.settings.specialIncidents.hellGreenhouse.quota
            runtime.state = runtime.state.copy(incidentProgress = quota,
                hellGreenhouse = runtime.state.hellGreenhouse!!.copy(cooled = quota, harvested = (0 until quota).toSet(), finished = true))
            owner.update(runtime)
            (runtime.state.incidentType == FarmIncidentType.HELL_GREENHOUSE) shouldBe false
            owner.cleanup()
        } }
    }
})
