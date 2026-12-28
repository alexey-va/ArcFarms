package ru.ruscrafting.farms.paper.navigation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.MineShiftFloor
import ru.ruscrafting.farms.config.NetworkSettings
import ru.ruscrafting.farms.config.TeleportDestination
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.network.ActivityNetworkGateway
import ru.ruscrafting.farms.network.TravelTicket
import ru.ruscrafting.farms.paper.CuboidRegionGateway
import ru.ruscrafting.farms.paper.WorksiteModuleRegistry
import ru.ruscrafting.farms.paper.farm.FarmRuntimeRegistry
import ru.ruscrafting.farms.paper.farm.point.FarmPointService
import ru.ruscrafting.farms.paper.mine.ImmediateMineJournal
import ru.ruscrafting.farms.paper.mine.immediateMinePort
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import ru.ruscrafting.farms.paper.mine.testMineComponentGraph
import java.util.UUID
import java.util.concurrent.CompletableFuture

class MineShiftTravelMockBukkitTest : FunSpec({
    test("local travel and a claimed ticket use the live shift landing and keep the configured entry as fallback") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val world = paper.server.addSimpleWorld("world")
            world.getChunkAt(0, 0).load()
            val landing = Location(world, 4.5, 65.0, 5.5)
            landing.block.getRelative(0, -1, 0).type = Material.STONE
            landing.block.type = Material.AIR
            landing.block.getRelative(0, 1, 0).type = Material.AIR
            val lift = mockk<MineLiftAccess>(relaxed = true) {
                every { floors() } returns listOf(MineLiftAccess.FloorSnapshot("middle", landing.y, landing))
            }
            val base = mineV2Settings()
            val order = base.orders.first().copy(shiftFloor = MineShiftFloor("middle", 60, 69))
            val zone = base.copy(miningOnly = true, orders = listOf(order))
            val port = immediateMinePort()
            val graph = testMineComponentGraph(paper.createSimplePlugin("TravelMine"), CuboidRegionGateway(),
                port, clock = { 1_000L }, journal = ImmediateMineJournal(), lift = lift)
            graph.module.rebuild(listOf(zone), emptyMap(), 5_000L)
            val runtime = requireNotNull(graph.registry.byId(zone.id))
            val config = mockk<ArcFarmsConfig> {
                every { serverId } returns "spawn"
                every { network } returns NetworkSettings(true, setOf("spawn"), false, true, true, 30)
            }
            val id = UUID.randomUUID()
            val arrivals = mutableListOf<Location>()
            val player = mockk<Player>(relaxed = true) {
                every { uniqueId } returns id
                every { isOnline } returns true
                every { teleportAsync(capture(arrivals)) } returns CompletableFuture.completedFuture(true)
            }
            val network = mockk<ActivityNetworkGateway> {
                every { claimTravelTicket(id, "spawn") } returns CompletableFuture.completedFuture(
                    TravelTicket(ActivityKind.MINE, "spawn", 1L, 1000L))
            }
            val points = mockk<FarmPointService> {
                every { destination(ActivityKind.MINE, any()) } returns
                    TeleportDestination("spawn", world.name, 11.5, 80.0, 5.5, 0f, 0f)
            }
            val service = ActivityTravelService({ config }, mockk(relaxed = true), port, port, port, network,
                mockk(), points, FarmRuntimeRegistry(), WorksiteModuleRegistry(listOf(graph.module)))
            service.travel(player, ActivityKind.MINE)
            runtime.state = runtime.state.copy(sequence = 1, phase = MinePhase.MINING, orderId = order.id)
            service.claimJoin(player)
            landing.block.getRelative(0, 1, 0).type = Material.STONE
            service.travel(player, ActivityKind.MINE)
            arrivals shouldBe listOf(landing, landing, Location(world, 11.5, 80.0, 5.5))
            verify(exactly = 1) { network.claimTravelTicket(id, "spawn") }
        } finally {
            paper.close()
        }
    }
})
