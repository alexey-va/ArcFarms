package ru.ruscrafting.farms.paper.mine.incident

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BlockFace
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.entity.Interaction
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.persistence.PersistentDataType
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.ZoneReference
import ru.ruscrafting.farms.domain.MineIncidentState
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.MineWorkingEngine
import ru.ruscrafting.farms.domain.MineWorkingPlacement
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidRegionGateway
import ru.ruscrafting.farms.paper.farm.care.mole.FarmMoleBurrowWorksiteSceneCodec
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmBlockDataDecoder
import ru.ruscrafting.farms.paper.mine.ImmediateMineJournal
import ru.ruscrafting.farms.paper.mine.MineComponentGraph
import ru.ruscrafting.farms.paper.mine.testMineComponentGraph
import ru.ruscrafting.farms.paper.mine.prewarmIncidentCandidates
import ru.ruscrafting.farms.paper.mine.immediateMinePort
import ru.ruscrafting.farms.paper.mine.working.MineWorkingLayout
import ru.ruscrafting.farms.paper.mine.incident.entity.MineIncidentEntityKind
import ru.ruscrafting.farms.paper.mine.index.MineAnchorRole
import ru.ruscrafting.farms.paper.mine.index.MineBlockIndex
import ru.ruscrafting.farms.paper.mine.index.MineIndexDefinition
import ru.ruscrafting.farms.paper.mine.index.MineIndexedTarget
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItems
import ru.ruscrafting.farms.paper.worksite.scene.WorksitePreparedSceneRecord

class MineWorldIncidentsMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    test("nest prewarm checks each of the 13 live blocks once and rejects a bad centre or edge") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val centre = WorksitePosition(world.name, 7, 63, 7)
        world.getBlockAt(centre.x, centre.y, centre.z).type = Material.STONE
        val graph = worldGraph(paper, ImmediateMineJournal(), WorldIncidentItems(), "NestStock")
        val runtime = graph.registry.byId("old_shafts")!!
        val type = MineIncidentType.CREATURE_NEST
        val edge = centre.copy(x = centre.x + 2)
        for (blocked in listOf(null, centre, edge)) {
            val checks = mutableListOf<WorksitePosition>()
            val index = mockk<MineBlockIndex> {
                every { incidentTargets(any(), any(), any(), any()) } answers { emptyList<WorksitePosition>().iterator() }
                every { incidentTargets("old_shafts", MineAnchorRole.NEST, false, null) } answers { listOf(centre).iterator() }
                every { isLiveTarget("old_shafts", any(), MineAnchorRole.NEST, any()) } answers {
                    val point = secondArg<WorksitePosition>()
                    checks.add(point)
                    point != blocked
                }
                every { allowsEvent(any()) } returns true
            }
            val stock = MineIncidentCandidateStock(index)
            // Complete sliced iterators without advancing the 15 second refresh clock.
            repeat(100) { stock.prewarm(runtime, 1_000L) }
            checks.first() shouldBe centre
            checks.size shouldBe if (blocked == centre) 1 else 13
            checks.distinct() shouldBe checks
            stock.candidates(runtime, type) shouldBe if (blocked == null) listOf(centre) else emptyList()
        }
    }

    test("flood reserve stops when full, refills after consumption and rejects changed terrain on start") {
        val world = paper.server.addSimpleWorld("world")
        for (x in 1..14) for (z in 1..14) world.getBlockAt(x, 63, z).type = Material.STONE
        val anchors = (3..12).map { x -> WorksitePosition(world.name, x, 63, 7) }
        val graph = worldGraph(paper, ImmediateMineJournal(), WorldIncidentItems(), "FloodReserve")
        val runtime = graph.registry.byId("old_shafts")!!
        val stock = graph.candidateStock
        val type = MineIncidentType.FLOODING
        index(graph, runtime, anchors.map { MineIndexedTarget(it, setOf(MineAnchorRole.NEST)) })

        graph.prewarmIncidentCandidates(runtime)
        val reserve = stock.candidates(runtime, type)
        reserve shouldBe anchors.take(8)
        val full = stock.report(runtime, type, 1)
        full.considered shouldBe 8

        graph.prewarmIncidentCandidates(runtime, now = 20_000L)
        stock.candidates(runtime, type) shouldBe reserve
        stock.report(runtime, type, 1) shouldBe full

        stock.discardFloodCandidate(runtime, reserve.last())
        graph.prewarmIncidentCandidates(runtime, now = 20_001L)
        val replenished = reserve.dropLast(1) + anchors[8]
        stock.candidates(runtime, type) shouldBe replenished

        val stale = replenished.first()
        world.getBlockAt(stale.x, stale.y + 1, stale.z).type = Material.STONE
        val expected = orderMineIncidentPositions(runtime, replenished - stale, 1, 0xF100DL).first()
        graph.flooding.start(runtime, required = 1, now = 20_002L) shouldBe true
        runtime.state.objective!!.targets.single().position shouldBe expected
        stock.candidates(runtime, type) shouldBe (replenished - stale - expected)
    }

    test("flood footprint visits cells in seeded order and excludes obstructed cells") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        for (x in 1..9) for (z in 1..9) world.getBlockAt(x, 63, z).type = Material.STONE
        val graph = worldGraph(paper, ImmediateMineJournal(), WorldIncidentItems(), "FloodOrder")
        val runtime = graph.registry.byId("old_shafts")!!
        val anchor = WorksitePosition(world.name, 5, 63, 5)
        world.getBlockAt(6, 64, 5).type = Material.STONE
        world.getBlockAt(5, 64, 6).type = Material.WATER

        // The odd shift sequence starts at east, then south, west and north.
        runtime.floodFootprint(anchor, limit = 5) shouldBe listOf(
            anchor.copy(y = 64),
            anchor.copy(y = 64, z = 6),
            anchor.copy(x = 4, y = 64),
            anchor.copy(y = 64, z = 4),
            anchor.copy(x = 6, y = 64, z = 6),
        )
    }

    test("flood water pauses without players and reconstructs from the durable journal after restart") {
        val world = paper.server.addSimpleWorld("world")
        val floorPlane = (0..14).flatMap { x -> (1..3).map { z ->
            world.getBlockAt(x, 63, z).also { it.type = Material.STONE }
        } }
        val floors = listOf(1, 4, 7, 10, 13).map { x -> world.getBlockAt(x, 63, 2) }
        val journal = ImmediateMineJournal()
        val items = WorldIncidentItems()
        val graph = worldGraph(paper, journal, items, "FloodA")
        val runtime = graph.registry.byId("old_shafts")!!
        index(graph, runtime, floors.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.NEST)) })
        graph.prewarmIncidentCandidates(runtime)
        graph.flooding.start(runtime, required = 2, now = 1_000L) shouldBe true
        val initial = graph.flooding.waterPositions(runtime)
        (initial.size in 20..30) shouldBe true
        initial.all { position -> world.getBlockAt(position.x, position.y - 1, position.z).type == Material.STONE } shouldBe true
        val source = initial.first()
        val sourceBlock = world.getBlockAt(source.x, source.y, source.z)
        val sourceCenter = Location(world, source.x + .5, source.y + .5, source.z + .5)
        sourceBlock.type shouldBe Material.WATER
        graph.flooding.guidancePosition(runtime) shouldBe sourceCenter
        sourceBlock.blockData.asString shouldBe "minecraft:water[level=0]"
        initial.drop(1).all { position -> world.getBlockAt(position.x, position.y, position.z).type == Material.AIR } shouldBe true
        graph.module.tick(31_000L)
        graph.flooding.waterPositions(runtime) shouldContainExactlyInAnyOrder initial
        sourceBlock.blockData.asString shouldBe "minecraft:water[level=0]"

        val persisted = runtime.state
        // Simulate fluid ticks drying the breach before the original scooper can be credited.
        sourceBlock.type = Material.AIR
        graph.flooding.guidancePosition(runtime) shouldBe null
        val restartedPort = immediateMinePort()
        val restarted = worldGraph(paper, journal, items, "FloodB", persisted, restartedPort)
        val restartedRuntime = restarted.registry.byId("old_shafts")!!
        index(restarted, restartedRuntime, floors.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.NEST)) })
        restarted.flooding.reconcile(restartedRuntime) shouldBe 0
        restarted.flooding.waterPositions(restartedRuntime) shouldContainExactlyInAnyOrder initial
        initial.count { it.blockType() == Material.WATER } shouldBe 1
        restarted.flooding.guidancePosition(restartedRuntime) shouldBe sourceCenter
        restartedRuntime.state.incident!!.progress shouldBe 0

        val player = paper.server.addPlayer("PumpOperator")
        restarted.incidentSet.tick(restartedRuntime, 1_001L, emptyList())
        val target = restartedRuntime.state.objective!!.targets.single()
        val feedback = mockk<Player>(relaxed = true)
        every { feedback.uniqueId } returns player.uniqueId
        every { feedback.location } returns player.location
        every { feedback.gameMode } returns org.bukkit.GameMode.SURVIVAL
        every { feedback.rayTraceBlocks(6.0, org.bukkit.FluidCollisionMode.ALWAYS) } returns null
        val beforeScoops = restarted.flooding.waterPositions(restartedRuntime).toSet()
        val first = beforeScoops.first()
        val guest = paper.server.addPlayer("FloodUnauthorized")
        every { restartedPort.hasAccess(guest, any()) } returns false
        val water = world.getBlockAt(first.x, first.y, first.z)
        guest.teleport(water.location.clone().add(.5, 1.0, .5))
        guest.inventory.setItemInMainHand(ItemStack(Material.BUCKET))
        val denied = org.bukkit.event.player.PlayerBucketFillEvent(guest, water, water, BlockFace.UP,
            Material.BUCKET, ItemStack(Material.WATER_BUCKET), EquipmentSlot.HAND)
        restarted.incidentSet.onBucketFill(denied) shouldBe true
        denied.isCancelled shouldBe true
        restarted.flooding.waterPositions(restartedRuntime).toSet() shouldBe beforeScoops
        val flow = beforeScoops.drop(1).first()
        val flowing = world.getBlockAt(flow.x, flow.y, flow.z)
        flowing.setType(Material.WATER, false)
        val firstEvent = PlayerInteractEvent(
            feedback, Action.RIGHT_CLICK_BLOCK, ItemStack(Material.BUCKET),
            world.getBlockAt(first.x, first.y, first.z), BlockFace.UP, EquipmentSlot.HAND,
        )
        restarted.flooding.onInteract(firstEvent) shouldBe true
        firstEvent.item!!.type shouldBe Material.BUCKET
        items.toolIssues shouldBe 0
        verify(exactly = 1) { feedback.playSound(any<Location>(), Sound.BLOCK_WATER_AMBIENT, 0.75f, 1.15f) }
        restartedRuntime.state.phase shouldBe MinePhase.INCIDENT
        restarted.flooding.waterPositions(restartedRuntime).size shouldBe beforeScoops.size - 1
        restarted.flooding.guidancePosition(restartedRuntime) shouldBe Location(world, flow.x + .5, flow.y + .5, flow.z + .5)
        flowing.type = Material.AIR
        while (restartedRuntime.state.phase == MinePhase.INCIDENT) {
            val next = restarted.flooding.waterPositions(restartedRuntime).first()
            val water = world.getBlockAt(next.x, next.y, next.z)
            // MockBukkit does not run vanilla fluid ticks. Mark the next durable
            // cell as water so this fixture can exercise the scoop handler; that
            // handler checks the material, not the flowing-water level.
            water.type shouldBe Material.AIR
            water.setType(Material.WATER, false)
            player.teleport(water.location.clone().add(.5, 1.0, .5))
            player.inventory.setItemInMainHand(ItemStack(Material.BUCKET))
            val scoop = org.bukkit.event.player.PlayerBucketFillEvent(player, water, water, BlockFace.UP,
                Material.BUCKET, ItemStack(Material.WATER_BUCKET), EquipmentSlot.HAND)
            val before = restarted.flooding.waterPositions(restartedRuntime).size
            restarted.incidentSet.onBucketFill(scoop) shouldBe true
            scoop.isCancelled shouldBe true
            player.inventory.itemInMainHand.type shouldBe Material.BUCKET
            restarted.flooding.waterPositions(restartedRuntime).size shouldBe before - 1
        }
        restartedRuntime.state.phase shouldBe MinePhase.MINING
        restarted.flooding.guidancePosition(restartedRuntime) shouldBe null
        initial.all { world.getBlockAt(it.x, it.y, it.z).type == Material.AIR } shouldBe true
    }

    test("power failure is unavailable and an old active scene is retired with its lights") {
        val world = paper.server.addSimpleWorld("world")
        val switches = (1..5).map { x -> world.getBlockAt(x, 64, 5).also { it.type = Material.STONE } }
        val graph = worldGraph(paper, ImmediateMineJournal(), WorldIncidentItems(), "Power")
        val runtime = graph.registry.byId("old_shafts")!!
        index(graph, runtime, switches.map { MineIndexedTarget(it.position(), setOf(MineAnchorRole.POWER)) })
        graph.admin.forceIncident("old_shafts", MineIncidentType.POWER_FAILURE, 1_000L) shouldBe false
        // Reconstruct a persisted scene created by the previous version.
        graph.powerFailure.start(runtime, required = 2, now = 1_000L) shouldBe true
        val lights = graph.powerFailure.lightPositions(runtime)
        graph.incidentSet.tick(runtime, 1_001L, emptyList())
        runtime.state.phase shouldBe MinePhase.MINING
        lights.all { world.getBlockAt(it.x, it.y, it.z).type == Material.AIR } shouldBe true
    }

    listOf(0, 2, 3, 4).forEach { geometryVersion ->
        test("saved tunnel geometry v$geometryVersion is retired and its journal restores the old route") {
            val world = paper.server.addSimpleWorld("world")
            val plugin = paper.createSimplePlugin("MineLegacyWorkingV$geometryVersion")
            val settings = mineV2Settings().copy(
                reference = ZoneReference(world.name, null, CuboidBounds(-16, 50, -16, 64, 90, 64)),
            )
            val graph = testMineComponentGraph(
                plugin, CuboidRegionGateway(), immediateMinePort(),
                clock = { 1_000L }, journal = ImmediateMineJournal(),
            ).also { it.module.rebuild(
                listOf(settings),
                mapOf("old_shafts" to MineShiftState(
                    engineVersion = 2, phase = MinePhase.MINING, sequence = 1, orderId = "ore_run",
                )),
                5_000L,
            ) }
            val runtime = graph.registry.byId("old_shafts")!!
            val placement = MineWorkingPlacement(
                WorksitePosition(world.name, 5, 63, 5), 0, "legacy-floor", geometryVersion = geometryVersion,
            )
            val plan = MineWorkingLayout.plan(MineIncidentType.TUNNEL_DRIVE, placement)
            val oldRoutePosition = plan.blocks.keys.maxBy(WorksitePosition::z)
            val activeData = plan.blocks.getValue(oldRoutePosition)
            // Keep the rollback visible even when this legacy route used stone at its endpoint.
            val originalData = if (activeData == "minecraft:stone") "minecraft:air" else "minecraft:stone"
            val oldRouteBlock = world.getBlockAt(oldRoutePosition.x, oldRoutePosition.y, oldRoutePosition.z)
            oldRouteBlock.setBlockData(MockBukkitFarmBlockDataDecoder.decode(originalData), false)

            val chunk = oldRouteBlock.chunk.also { it.load() }
            val journalKey = NamespacedKey(plugin, "mine_working_v1")
            val sceneId = 9
            val record = WorksitePreparedSceneRecord(
                world = world.name,
                zoneId = runtime.settings.id,
                sequence = runtime.state.sequence,
                sceneId = sceneId,
                x = oldRoutePosition.x,
                y = oldRoutePosition.y,
                z = oldRoutePosition.z,
                originalData = originalData,
                activeData = activeData,
                marker = "NONE",
                totalRecords = 1,
            )
            val codec = FarmMoleBurrowWorksiteSceneCodec(plugin, "mine_working")
            chunk.persistentDataContainer.set(
                journalKey,
                PersistentDataType.BYTE_ARRAY,
                codec.encode(listOf(record), world.name, chunk.x, chunk.z, world.minHeight, world.maxHeight),
            )
            oldRouteBlock.setBlockData(MockBukkitFarmBlockDataDecoder.decode(activeData), false)
            oldRouteBlock.blockData.asString shouldBe activeData

            runtime.state = runtime.state.copy(
                phase = MinePhase.INCIDENT,
                resumePhase = MinePhase.MINING,
                incident = MineIncidentState(
                    MineIncidentType.TUNNEL_DRIVE,
                    required = 93,
                    startedAt = 1_000L,
                    objectiveNonce = sceneId.toLong(),
                    working = MineWorkingEngine.initial(MineIncidentType.TUNNEL_DRIVE, placement),
                ),
            )

            graph.module.activateLoadedState()

            runtime.state.phase shouldBe MinePhase.MINING
            runtime.state.incident shouldBe null
            oldRouteBlock.blockData.asString shouldBe activeData
            graph.incidentSet.process()
            oldRouteBlock.blockData.asString shouldBe originalData
            chunk.persistentDataContainer.has(journalKey, PersistentDataType.BYTE_ARRAY) shouldBe false
        }
    }

})

private fun worldGraph(
    paper: MockBukkitTestRuntime,
    journal: ImmediateMineJournal,
    items: WorldIncidentItems,
    name: String,
    state: MineShiftState = MineShiftState(engineVersion = 2, phase = MinePhase.MINING, sequence = 1, orderId = "ore_run"),
    port: ru.ruscrafting.farms.paper.WorksiteRuntimePort = immediateMinePort(),
): MineComponentGraph = testMineComponentGraph(
    paper.createSimplePlugin("MineWorld$name"), CuboidRegionGateway(), port,
    clock = { 1_000L }, journal = journal, serviceItems = items,
).also { it.module.rebuild(listOf(mineV2Settings()), mapOf("old_shafts" to state), 5_000L) }

private fun index(graph: MineComponentGraph, runtime: ru.ruscrafting.farms.paper.mine.MineRuntime, targets: List<MineIndexedTarget>) {
    graph.index.replaceZone(
        MineIndexDefinition(runtime.settings.id, runtime.region, setOf(Material.STONE)),
        listOf(runtime.region.world.getChunkAt(0, 0)), targets,
    )
}

private fun objectiveHitbox(
    graph: MineComponentGraph,
    world: org.bukkit.World,
    kind: MineIncidentEntityKind,
    targetId: String,
): Interaction = world.entities.filterIsInstance<Interaction>().single { entity ->
    graph.objectiveMarkers.identity(entity)?.let { it.kind == kind && it.targetId == targetId } == true
}

private class WorldIncidentItems : WorksiteServiceItems {
    private val issued = mutableMapOf<java.util.UUID, ServiceItemIdentity>()
    var active: (ServiceItemIdentity) -> Boolean = { true }
    var toolIssues: Int = 0
    override fun issue(player: Player, identity: ServiceItemIdentity, material: Material, name: net.kyori.adventure.text.Component): ItemStack? {
        if (!active(identity)) return null
        return ItemStack(material).also { player.inventory.addItem(it); issued[player.uniqueId] = identity }
    }
    override fun issueHeld(
        player: Player,
        identity: ServiceItemIdentity,
        material: Material,
        name: net.kyori.adventure.text.Component,
        customModelData: Int,
        itemModel: org.bukkit.NamespacedKey?,
    ): ItemStack? {
        toolIssues++
        return issue(player, identity, material, name)
    }
    override fun consume(player: Player, expected: ServiceItemIdentity): Boolean =
        (issued[player.uniqueId] == expected).also { if (it) issued.remove(player.uniqueId) }
    override fun identity(item: ItemStack?): ServiceItemIdentity? = null
    override fun isServiceItem(item: ItemStack?): Boolean = false
}

private fun org.bukkit.block.Block.position() = WorksitePosition(world.name, x, y, z)
