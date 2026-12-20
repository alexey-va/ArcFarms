package ru.ruscrafting.farms.paper.mine.expedition

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Interaction
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionPlan
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry

class MineExpeditionMarkerOwnershipTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    lateinit var scheduler: TestTaskScheduler

    beforeEach {
        paper = MockBukkitTestRuntime.open()
        scheduler = TestTaskScheduler()
        Tasks.install(scheduler)
    }
    afterEach {
        try { paper.close() } finally { Tasks.reset() }
    }

    test("expedition click routing ignores a same-key marker owned by another renderer") {
        val world = paper.server.addSimpleWorld("world")
        val plugin = paper.createSimplePlugin("MineExpeditionMarkerOwnership")
        val markerLocation = Location(world, 0.5, 64.0, 0.5)
        val hitbox = world.spawn(markerLocation, Interaction::class.java)
        hitbox.persistentDataContainer.set(
            NamespacedKey(plugin, "mine_expedition_control"),
            PersistentDataType.STRING,
            "working-return:zone-a/return-lift",
        )

        try {
            val player = paper.server.addPlayer("MarkerClicker")
            player.teleport(markerLocation)
            val event = PlayerInteractEntityEvent(player, hitbox, EquipmentSlot.HAND)

            controller(plugin).onInteractEntity(event) shouldBe false
            event.isCancelled shouldBe false
        } finally {
            hitbox.remove()
        }
    }

    test("noninteractive block objectives leave the block attack path open") {
        val world = paper.server.addSimpleWorld("world")
        val plugin = paper.createSimplePlugin("MineExpeditionBreakMarker")
        var nanos = 0L
        var readCost = 3_000_000L
        val markers = MineExpeditionMarkers(plugin, renderer = mockk(relaxed = true),
            nanoTime = { nanos.also { nanos += readCost } })
        val target = MineExpeditionMarkers.Target(
            id = "ore_break",
            location = Location(world, 0.5, 64.0, 0.5),
            material = Material.STONE,
            label = Component.text("ore"),
            block = true,
            interactive = false,
        )
        try {
            failOnUnsupportedMockBukkitOperation {
                // A slow frame can exhaust the spawn budget before the first hitbox.
                markers.reconcile("scene:1", listOf(target))
                world.entities.filterIsInstance<Interaction>().size shouldBe 0

                readCost = 0L
                markers.reconcile("scene:1", listOf(target))
                val hitbox = world.entities.filterIsInstance<Interaction>().single()
                markers.ownedIdentity(hitbox) shouldBe "scene:1/ore_break"
                hitbox.interactionWidth shouldBe 0f
                hitbox.interactionHeight shouldBe 0f

                markers.reconcile("scene:1", listOf(target.copy(interactive = true)))
                val active = world.entities.filterIsInstance<Interaction>().single()
                markers.ownedIdentity(hitbox) shouldBe null
                markers.ownedIdentity(active) shouldBe "scene:1/ore_break"
                (active.interactionWidth > 0f && active.interactionHeight > 0f) shouldBe true
            }
        } finally {
            markers.cleanup()
        }
    }

    test("expedition chunk cleanup leaves the separate working-return namespace alive") {
        val world = paper.server.addSimpleWorld("world")
        val plugin = paper.createSimplePlugin("MineWorkingReturnNamespace")
        val markerLocation = Location(world, 0.5, 64.0, 0.5)
        val hitbox = world.spawn(markerLocation, Interaction::class.java)
        hitbox.persistentDataContainer.set(
            NamespacedKey(plugin, "mine_working_return"),
            PersistentDataType.STRING,
            "working-return:zone-a/return-lift",
        )

        try {
            controller(plugin).onChunkLoad(world.getChunkAt(0, 0))
            hitbox.isValid shouldBe true
        } finally {
            hitbox.remove()
        }
    }

    test("stock expedition waits for an observer before building markers while world preparation keeps running") {
        val lobby = paper.server.addSimpleWorld("lobby")
        val sceneWorld = paper.server.addSimpleWorld("expedition")
        val plugin = paper.createSimplePlugin("MineExpeditionIdle")
        val observer = paper.server.addPlayer("MineObserver")
        observer.teleport(Location(lobby, 0.5, 64.0, 0.5))
        observer.gameMode = GameMode.SPECTATOR
        val exit = Location(sceneWorld, 0.5, 64.0, 0.5)
        val factory = mockk<MineExpeditionPlan> { every { kind } returns MineExpeditionKind.DEAD_FACTORY }
        val scene = mockk<MineExpeditionScene>(relaxed = true) {
            every { world } returns sceneWorld
            every { ready } returns true
            every { reserved } returns true
            every { plan } returns factory
            every { journalSequence } returns 1L
            every { station("entry") } returns exit
        }
        val expeditions = mockk<MineExpeditionWorld>(relaxed = true) {
            every { allScenes() } returns listOf(scene)
        }
        val markers = MineExpeditionMarkers(plugin, renderer = mockk(relaxed = true), nanoTime = { 0L })
        val controller = controller(plugin, expeditions, markers)
        try {
            failOnUnsupportedMockBukkitOperation {
                controller.updateVisuals(1_000L)
                verify(exactly = 1) { expeditions.process() }
                sceneWorld.entities.filterIsInstance<Interaction>().size shouldBe 0

                observer.teleport(exit)
                controller.updateVisuals(2_000L)
                sceneWorld.entities.filterIsInstance<Interaction>().size shouldBe 1
            }
        } finally {
            markers.cleanup()
        }
    }
})

private fun controller(
    plugin: Plugin,
    expeditions: MineExpeditionWorld = mockk(relaxed = true),
    markers: MineExpeditionMarkers = MineExpeditionMarkers(plugin),
) = MineExpeditionController(
    plugin = plugin,
    registry = MineRuntimeRegistry(),
    world = expeditions,
    incidents = mockk(relaxed = true),
    travel = mockk(relaxed = true),
    surfacePoint = { null },
    access = mockk(relaxed = true),
    statePort = mockk(relaxed = true),
    locale = null,
    clock = { 0L },
    markers = markers,
)
