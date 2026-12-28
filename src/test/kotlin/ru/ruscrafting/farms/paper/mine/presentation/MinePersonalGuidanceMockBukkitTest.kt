package ru.ruscrafting.farms.paper.mine.presentation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.config.ZoneReference
import ru.ruscrafting.farms.domain.MineIncidentState
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.MineWorkingPlacement
import ru.ruscrafting.farms.domain.MineWorkingStage
import ru.ruscrafting.farms.domain.MineWorkingState
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidRegionGateway
import ru.ruscrafting.farms.paper.mine.MineRuntimeFactory
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.index.MineIndexDefinition
import ru.ruscrafting.farms.paper.mine.index.MineIndexedTarget
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import ru.ruscrafting.farms.paper.mine.point.galleryTurn
import ru.ruscrafting.farms.paper.mine.working.MineDriveBoarding
import ru.ruscrafting.farms.paper.mine.working.WorkingVisit
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteGuidanceTarget
import java.nio.file.Path

class MinePersonalGuidanceMockBukkitTest : FunSpec({
    test("on the landing the ore order stays visible while guidance avoids the drop, then returns to the vein") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("rc_atelier_compact_mine")
            for (x in 1..2) for (z in 1..2) world.getChunkAt(x, z).load()
            val landing = Location(world, 28.5, 97.0, 43.5)
            landing.block.getRelative(0, -1, 0).type = Material.SPRUCE_PLANKS
            val base = mineV2Settings()
            val settings = base.copy(reference = ZoneReference(world.name, null, CuboidBounds(0, 72, 0, 90, 119, 90)),
                miningOnly = true, orders = base.orders.map { it.copy(shiftFloor = MineShiftFloor("middle", 96, 109),
                    resourceRequirements = mapOf("IRON" to 2)) })
            val runtime = MineRuntimeFactory.build(listOf(settings), emptyMap(), 5_000L, CuboidRegionGateway()).single()
            val positions = listOf(17 to 42, 18 to 42, 18 to 32, 19 to 32).map { (x, z) ->
                world.getBlockAt(x, 98, z).type = Material.IRON_ORE
                MineIndexedTarget(WorksitePosition(world.name, x, 98, z), setOf(MineAnchorRole.MINEABLE))
            }
            val index = MineBlockIndex(paper.createSimplePlugin("OreLanding"))
            index.replaceZone(MineIndexDefinition(settings.id, runtime.region, runtime.mineableMaterials),
                world.loadedChunks.toList(), positions)
            val ores = MineOrderOreGuidance(index)
            val lift = mockk<MineLiftAccess>(relaxed = true)
            every { lift.floors() } returns listOf(MineLiftAccess.FloorSnapshot("middle", landing.y, landing))
            val travel = MineShiftArrival(lift, ores, mockk())
            val config = mockk<ArcFarmsConfig>()
            every { config.useClientLocale } returns false
            every { config.defaultLocale } returns "ru"
            val root = Path.of(requireNotNull(System.getProperty("arcfarms.projectDir"))).resolve("src/main/resources")
            val source = MineGuidanceSource(MineRuntimeRegistry(), mockk(), ArcFarmsLocale(root) { config },
                lift = lift, oreGuidance = ores)
            val plain = PlainTextComponentSerializer.plainText()
            for (phase in listOf(MinePhase.IDLE, MinePhase.COOLDOWN, MinePhase.MINING)) {
                runtime.state = MineShiftState(engineVersion = 2, sequence = 18, phase = phase, orderId = "ore_run")
                (travel.location(runtime, landing).direction.z < -.99) shouldBe true
            }
            val miner = paper.server.addPlayer("OreMiner").apply { teleport(landing) }
            val before = source.view(miner, runtime)
            before.targets.single().position shouldBe Location(world, 28.5, 97.0, 35.5)
            plain.serialize(before.subtitle) shouldBe "Идите по стрелке"
            before.sidebarRows.map(plain::serialize).contains("Железо: 0/2") shouldBe true
            miner.teleport(Location(world, 25.5, 97.0, 33.5))
            val after = source.view(miner, runtime)
            after.targets.single().position shouldBe Location(world, 18.0, 98.5, 34.0)
            plain.serialize(after.subtitle) shouldBe "Добыча · Железо"
            runtime.state = runtime.state.copy(minedByMaterial = mapOf("IRON" to 2))
            miner.teleport(landing)
            source.view(miner, runtime).targets shouldBe emptyList()
        }
    }

    test("arrival, turns and the first reachable rail seat describe the same step without repeating titles") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("rc_atelier_compact_mine")
            for (x in 1..4) for (z in 1..2) world.getChunkAt(x, z).load()
            val landing = Location(world, 28.5, 97.0, 43.5, -90f, 0f)
            landing.block.getRelative(0, -1, 0).type = Material.STONE
            landing.block.type = Material.AIR
            landing.block.getRelative(0, 1, 0).type = Material.AIR
            val base = mineV2Settings()
            val settings = base.copy(reference = ZoneReference(world.name, null, CuboidBounds(0, 72, 0, 90, 119, 90)),
                miningOnly = true, orders = base.orders.map { it.copy(shiftFloor = MineShiftFloor("middle", 91, 103)) })
            val runtime = MineRuntimeFactory.build(listOf(settings), emptyMap(), 5_000L, CuboidRegionGateway()).single()
            val gate = MineWorkingPlacement(WorksitePosition(world.name, 72, 96, 27), 3, "middle")
            val working = MineWorkingState(gate, MineWorkingStage.EXCAVATE)
            val rail = MineIncidentState(MineIncidentType.RAIL_EXTENSION, 27, working = working)
            runtime.state = MineShiftState(engineVersion = 2, sequence = 18, phase = MinePhase.INCIDENT,
                orderId = "ore_run", incident = rail)
            val lift = mockk<MineLiftAccess>(relaxed = true)
            every { lift.floors() } returns listOf(MineLiftAccess.FloorSnapshot("middle", landing.y, landing))
            val travel = MineShiftArrival(lift, mockk(relaxed = true), mockk())
            val arrival = travel.location(runtime, landing)
            (arrival.direction.z < -.99) shouldBe true
            landing.yaw shouldBe -90f
            val visitor = paper.server.addPlayer("RailMiner").apply { teleport(arrival) }
            val config = mockk<ArcFarmsConfig>()
            every { config.useClientLocale } returns false
            every { config.defaultLocale } returns "ru"
            val root = Path.of(requireNotNull(System.getProperty("arcfarms.projectDir"))).resolve("src/main/resources")
            val messages = ArcFarmsLocale(root) { config }
            val plain = PlainTextComponentSerializer.plainText()
            val cart = Location(world, 74.5, 97.5, 27.5)
            val source = MineGuidanceSource(MineRuntimeRegistry(), mockk(), messages, lift = lift,
                workingTargets = { _, miner -> listOf(MineDriveBoarding.RAIL.target(cart, 270f, 96, miner.eyeLocation)) },
                workingHint = { _, _, _ -> Component.text("Board") })
            fun view() = source.view(visitor, runtime)
            val first = view()
            first.targets.single().position shouldBe Location(world, 28.5, 97.0, 35.5)
            plain.serialize(first.subtitle) shouldBe "Идите по стрелке"
            first.barName shouldBe first.subtitle
            every { config.defaultLocale } returns "en"
            plain.serialize(view().subtitle) shouldBe "Follow the arrow"
            visitor.teleport(Location(world, 46.5, 97.0, 25.5))
            view().targets.single().position shouldBe Location(world, 51.5, 97.0, 25.5)
            view().announcementKey shouldBe first.announcementKey
            visitor.teleport(Location(world, 70.5, 97.0, 28.5))
            view().targets.single().id shouldBe "working_rail-board"
            view().announcementKey shouldBe first.announcementKey
            visitor.teleport(Location(world, 71.5, 97.0, 27.5))
            plain.serialize(view().subtitle) shouldBe "Board"
            (view().announcementKey != first.announcementKey) shouldBe true
            view().targets.single().arrowScale shouldBe .62f
            runtime.state = runtime.state.copy(incident = rail.copy(working = working.copy(
                placement = gate.copy(entrance = gate.entrance.copy(x = 12)))))
            runtime.galleryTurn(landing, cart) shouldBe null
            runtime.state = runtime.state.copy(phase = MinePhase.EXTRACTION, incident = null,
                incidentSchedule = listOf(MineIncidentType.RAIL_EXTENSION))
            travel.location(runtime, landing) shouldBe arrival
            runtime.galleryTurn(landing.clone().add(0.0, 14.0, 0.0), cart) shouldBe null
        }
    }

    test("one shared incident routes each miner to the local panel, current station or personal underground step") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val above = paper.server.addPlayer("UpperMiner").apply { teleport(Location(world, 5.5, 80.0, 5.5)) }
            val here = paper.server.addPlayer("MiddleMiner").apply { teleport(Location(world, 5.5, 64.0, 5.5)) }
            val below = paper.server.addPlayer("LowerMiner").apply { teleport(Location(world, 5.5, 52.0, 5.5)) }
            val base = mineV2Settings()
            val settings = base.copy(miningOnly = true, orders = base.orders.map {
                it.copy(shiftFloor = MineShiftFloor("middle", 58, 71), resourceRequirements = mapOf("IRON" to 2))
            })
            val runtime = MineRuntimeFactory.build(listOf(settings), emptyMap(), 5_000L, CuboidRegionGateway()).single()
            val registry = MineRuntimeRegistry().apply { replace(listOf(runtime)) }
            runtime.state = MineShiftState(engineVersion = 2, sequence = 4, phase = MinePhase.INCIDENT, orderId = "ore_run",
                incident = MineIncidentState(MineIncidentType.FREIGHT_WINCH, required = 4, objectiveNonce = 12))
            fun stop(id: String, y: Double) = MineLiftAccess.FloorSnapshot(id, y, Location(world, 2.5, y, 4.5),
                panel = Location(world, 3.5, y, 2.5))
            val stops = listOf(stop("upper", 80.0), stop("middle", 64.0), stop("bottom", 52.0))
            val lift = mockk<MineLiftAccess>()
            every { lift.floors() } returns stops
            every { lift.isRiding(any()) } returns false
            val access = mockk<WorksiteAccessPort>(relaxed = true)
            every { access.hasAccess(any(), any()) } returns true
            val root = Path.of(requireNotNull(System.getProperty("arcfarms.projectDir"))).resolve("src/main/resources")
            val config = mockk<ArcFarmsConfig>()
            every { config.useClientLocale } returns false
            every { config.defaultLocale } returns "ru"
            val messages = ArcFarmsLocale(root) { config }
            val plain = PlainTextComponentSerializer.plainText()
            val station = WorksiteGuidanceTarget("crank", ObjectiveTargetRole("winch"), Location(world, 8.5, 64.0, 5.5), Color.YELLOW)
            var insideExpedition = false
            var insideWorking = false
            var exit: WorkingVisit.Exit? = null
            val source = MineGuidanceSource(registry, mockk(), messages, lift = lift, access = access,
                expeditionRuntime = { if (insideExpedition && it == above) runtime else null },
                workingVisit = { _, player -> if (insideWorking && player == above) exit ?: WorkingVisit.Active else null },
                workingHint = { mine, _, _ -> mine.state.incident?.let { Component.text("Turn the crank") } },
                workingTargets = { _, player ->
                    if (player == above && (insideWorking || insideExpedition)) listOf(station.copy(
                        id = "scene", position = Location(world, 6.5, 80.0, 6.5)))
                    else listOf(station, station.copy(id = "further", position = Location(world, 12.5, 64.0, 5.5)))
                })
            val incoming = requireNotNull(source.view(above.uniqueId))
            incoming.screenTitles shouldBe true
            plain.serialize(incoming.subtitle) shouldBe "На подъёмнике выберите 2 · Зелёные глубины"
            every { config.defaultLocale } returns "en"
            plain.serialize(requireNotNull(source.view(above.uniqueId)).subtitle) shouldBe "Take the lift to 2 · Lush depths"
            every { config.defaultLocale } returns "ru"
            incoming.targets.single().position shouldBe stops.first().panel
            incoming.targets.single().arrowTip shouldBe Location(world, 3.5, 82.7, 3.25)
            incoming.targets shouldBe source.particleTargets(above)
            source.particleTargets(below).single().position shouldBe stops.last().panel
            every { lift.isRiding(above.uniqueId) } returns true
            val riding = requireNotNull(source.view(above.uniqueId))
            riding.targets shouldBe emptyList()
            riding.screenTitles shouldBe false
            plain.serialize(riding.subtitle) shouldBe "2 · Зелёные глубины"
            every { lift.isRiding(above.uniqueId) } returns false
            val onSite = requireNotNull(source.view(here.uniqueId))
            onSite.targets.single().id shouldBe "crank"
            onSite.targets.single().arrowTip shouldBe Location(world, 8.5, 65.8, 5.5)
            plain.serialize(onSite.subtitle) shouldBe "Turn the crank"
            (onSite.announcementKey != incoming.announcementKey) shouldBe true
            below.teleport(here.location)
            source.particleTargets(below) shouldBe onSite.targets
            fun checkExcluded() {
                source.participants().contains(below) shouldBe false
                source.view(below.uniqueId) shouldBe null
                source.particleTargets(below) shouldBe emptyList()
            }
            below.gameMode = GameMode.SPECTATOR
            checkExcluded()
            below.gameMode = GameMode.SURVIVAL
            every { access.isAdminEditing(below) } returns true
            checkExcluded()
            every { access.isAdminEditing(below) } returns false
            every { access.isAdminInspecting(below) } returns true
            checkExcluded()
            every { access.isAdminInspecting(below) } returns false
            every { access.hasAccess(below, any()) } returns false
            checkExcluded()

            runtime.state = runtime.state.copy(incident = MineIncidentState(MineIncidentType.DEAD_FACTORY, required = 3))
            insideExpedition = true
            source.particleTargets(above).single().id shouldBe "scene"
            insideExpedition = false
            source.particleTargets(above).single().position shouldBe stops.first().panel
            val working = MineWorkingState(MineWorkingPlacement(WorksitePosition("world", 8, 63, 5), 1, "middle"),
                MineWorkingStage.EXCAVATE)
            runtime.state = runtime.state.copy(incident = MineIncidentState(MineIncidentType.TUNNEL_DRIVE, required = 3, working = working))
            insideWorking = true
            source.particleTargets(above).single().id shouldBe "scene"
            runtime.state = runtime.state.copy(phase = MinePhase.MINING, incident = null)
            exit = WorkingVisit.Exit(above.location.clone().add(4.0, 0.0, 0.0), viaHead = true)
            val returning = requireNotNull(source.view(above.uniqueId))
            returning.targets.single().position shouldBe exit.at
            returning.subtitle shouldBe messages.renderPath("mine.working.return-lift", above)
            returning.barName shouldBe returning.subtitle
            returning.sidebarRows.size shouldBe 3
            exit = exit.copy(viaHead = false)
            requireNotNull(source.view(above.uniqueId)).subtitle shouldBe messages.renderPath("mine.working.return-foot", above)
            plain.serialize(requireNotNull(source.view(here.uniqueId)).subtitle) shouldBe "Добыча · Железо"
            insideWorking = false
            source.particleTargets(above).single().position shouldBe stops.first().panel

            runtime.state = runtime.state.copy(phase = MinePhase.EXTRACTION,
                incidentSchedule = listOf(MineIncidentType.FREIGHT_WINCH), incidentCursor = 0)
            source.particleTargets(above).single().position shouldBe stops.first().panel
            val waiting = requireNotNull(source.view(here.uniqueId))
            plain.serialize(waiting.subtitle) shouldBe "Руда собрана. Готовим задание."
            waiting.barName shouldBe waiting.subtitle
            waiting.sidebarRows.size shouldBe 2
            waiting.targets shouldBe emptyList()
            runtime.state = runtime.state.copy(incidentCursor = 1)
            source.particleTargets(above) shouldBe emptyList()
            plain.serialize(requireNotNull(source.view(here.uniqueId)).subtitle) shouldBe "Завершение заказа"

            for (phase in listOf(MinePhase.EXTRACTION, MinePhase.COOLDOWN, MinePhase.IDLE)) {
                runtime.state = runtime.state.copy(phase = phase, incident = null)
                val view = requireNotNull(source.view(here.uniqueId))
                view.screenTitles shouldBe false
                view.targets shouldBe emptyList()
                view.barName shouldBe view.subtitle
                view.sidebarRows.size shouldBe 2
            }
        }
    }
})
