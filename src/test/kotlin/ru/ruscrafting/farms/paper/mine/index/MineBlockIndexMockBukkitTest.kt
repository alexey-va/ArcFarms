package ru.ruscrafting.farms.paper.mine.index

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.persistence.PersistentDataType
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidActivityRegion

class MineBlockIndexMockBukkitTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime

    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    test("lift shaft anchors are excluded on cached reads and final validation at every height") {
        val world=paper.server.addSimpleWorld("world")
        val plugin=paper.createSimplePlugin("ShaftIndex")
        val settings=ru.ruscrafting.farms.paper.mine.lift.MineLiftSettings("main",world.name,3.0,3.0,2.8,2.8,6.0,
            listOf(100.0,90.0).mapIndexed { i,y -> ru.ruscrafting.farms.paper.mine.lift.MineLiftFloor("f$i",y,
                ru.ruscrafting.farms.paper.mine.lift.LiftPoint(8.0,y,3.0),ru.ruscrafting.farms.paper.mine.lift.LiftPoint(8.0,y,2.0)) })
        val lift=io.mockk.mockk<ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess>()
        io.mockk.every { lift.excludesEvent(any()) } answers { settings.excludesEvent(firstArg()) }
        val definition=MineIndexDefinition("old_shafts",CuboidActivityRegion(world,"test",CuboidBounds(0,50,0,15,120,15)),setOf(Material.STONE))
        val index=MineBlockIndex(plugin,lift)
        val points=listOf(WorksitePosition("world",3,60,3),WorksitePosition("world",3,100,3),WorksitePosition("world",10,100,3))
        points.forEach { world.getBlockAt(it.x,it.y,it.z).type=Material.STONE }
        index.replaceZone(definition,listOf(world.getChunkAt(0,0)),points.map { MineIndexedTarget(it,setOf(MineAnchorRole.MINER,MineAnchorRole.NEST,MineAnchorRole.MINEABLE)) })
        for(role in listOf(MineAnchorRole.MINER,MineAnchorRole.NEST)) {
            index.targets("old_shafts",role) shouldBe setOf(points.last())
            index.loadedTargets("old_shafts",role) shouldBe setOf(points.last())
            index.incidentTargets("old_shafts", role).asSequence().filterNotNull().toList() shouldBe listOf(points.last())
            index.isLiveTarget("old_shafts",points.first(),role) shouldBe false
        }
        index.targets("old_shafts",MineAnchorRole.MINEABLE).size shouldBe 3
    }

    test("incident pass yields on sparse roles, preserves order across edits and rejects unloaded candidates") {
        val world = paper.server.addSimpleWorld("world")
        val chunks = listOf(0, 1).map { x -> world.getChunkAt(x, 0).also { it.load() } }
        val definition = MineIndexDefinition("old_shafts", CuboidActivityRegion(world, "test",
            CuboidBounds(0, 63, 0, 31, 80, 15)), setOf(Material.STONE))
        val index = MineBlockIndex(paper.createSimplePlugin("MineIncidentCursor"))
        fun position(x: Int) = WorksitePosition(world.name, x, 63, 5)
        val anchors = listOf(7, 2, 20).map(::position)
        anchors.forEach { world.getBlockAt(it.x, it.y, it.z).type = Material.STONE }
        val other = (0 until 96).map {
            MineIndexedTarget(WorksitePosition(world.name, it % 16, 70, it / 16), setOf(MineAnchorRole.MINEABLE))
        }
        val role = MineAnchorRole.NEST
        index.replaceZone(definition, chunks, other + anchors.map { MineIndexedTarget(it, setOf(role)) })
        fun scan() = index.incidentTargets(definition.zoneId, role)
        val pending = scan()
        pending.next() shouldBe null
        index.refreshBlock(definition, world.getBlockAt(2, 63, 5).also { it.type = Material.AIR })
        index.refreshBlock(definition, world.getBlockAt(4, 63, 5).also { it.type = Material.STONE })
        world.unloadChunk(1, 0)

        pending.asSequence().filterNotNull().toList() shouldBe anchors
        index.isLiveTarget(definition.zoneId, anchors[1], role) shouldBe false
        index.isLiveTarget(definition.zoneId, anchors[2], role) shouldBe false
        scan().asSequence().filterNotNull().toList() shouldBe listOf(position(7), position(4))
        world.isChunkLoaded(1, 0) shouldBe false
        world.getChunkAt(1, 0).load()
        scan().asSequence().filterNotNull().toList() shouldBe listOf(position(7), position(4), position(20))

        val flood = index.incidentTargets(definition.zoneId, role, flooding = true).asSequence().filterNotNull().iterator()
        flood.next() shouldBe position(7)
        index.replaceZone(definition, chunks, listOf(4, 7, 23).map { MineIndexedTarget(position(it), setOf(role)) })
        flood.asSequence().toList() shouldBe listOf(position(4), position(23))
    }

    test("nearby wall and ore queries preserve order and follow edits, chunk loads and zone replacement") {
        val world = paper.server.addSimpleWorld("world")
        val chunks = listOf(0, 1).map { x -> world.getChunkAt(x, 0).also { it.load() } }
        val definition = MineIndexDefinition("old_shafts", CuboidActivityRegion(world, "test",
            CuboidBounds(0, 60, 0, 31, 80, 15)), setOf(Material.STONE))
        val index = MineBlockIndex(paper.createSimplePlugin("MineNearby"))
        val wall = MineAnchorRole.SUPPORT
        val ore = MineAnchorRole.MINEABLE
        val at = org.bukkit.Location(world, 8.5, 65.5, 5.5)
        fun point(x: Int, y: Int = 65) = WorksitePosition(world.name, x, y, 5)
        fun target(p: WorksitePosition) = MineIndexedTarget(p, setOf(wall, ore))
        fun nearby(role: MineAnchorRole, radius: Int = 10) = index.nearbyTargets(definition.zoneId, role, at, radius)
        fun change(x: Int, material: Material) {
            val block = world.getBlockAt(x, 65, 5).also { it.type = material }
            world.getBlockAt(x, 66, 5).type = Material.AIR
            index.refreshBlock(definition, block)
        }

        val first = point(7)
        val second = point(2, 69)
        val boundary = point(18)
        index.replaceZone(definition, chunks, listOf(first, point(3, 70), second, boundary, point(19)).map(::target))
        repeat(2) {
            nearby(wall) shouldBe listOf(first, second, boundary)
            nearby(ore, 9) shouldBe listOf(first, second)
            nearby(MineAnchorRole.VENT) shouldBe emptyList()
        }
        val pending = index.incidentTargets(definition.zoneId, ore)
        change(7, Material.COBBLESTONE)
        nearby(ore) shouldBe listOf(second, boundary)
        nearby(wall) shouldBe listOf(first, second, boundary)
        change(7, Material.AIR)
        nearby(wall) shouldBe listOf(second, boundary)
        change(7, Material.STONE)
        nearby(wall) shouldBe listOf(second, first, boundary)
        nearby(ore) shouldBe listOf(second, first, boundary)
        pending.asSequence().filterNotNull().toList() shouldBe listOf(first, point(3, 70), second, boundary, point(19))
        index.flushChunk(chunks[1])
        world.unloadChunk(1, 0)
        nearby(wall) shouldBe listOf(second, first)
        world.isChunkLoaded(1, 0) shouldBe false
        world.getChunkAt(1, 0).load()
        nearby(wall) shouldBe listOf(second, first, boundary)
        index.replaceZone(definition, chunks, listOf(target(point(4))))
        nearby(wall) shouldBe listOf(point(4))
        nearby(ore) shouldBe listOf(point(4))
        index.flushDirty(Int.MAX_VALUE)
        world.getBlockAt(4, 65, 5).type = Material.AIR
        index.reconcileChunk(definition, chunks[0])
        nearby(wall) shouldBe emptyList()
        nearby(ore) shouldBe emptyList()
    }

    test("rail material filter keeps the legacy default and only gates walkable floors") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        fun floor(x: Int, material: Material): org.bukkit.block.Block {
            val block = world.getBlockAt(x, 63, 1).also { it.type = material }
            world.getBlockAt(x, 64, 1).type = Material.AIR
            world.getBlockAt(x, 65, 1).type = Material.AIR
            return block
        }

        MineAnchorClassifier.classify(floor(1, Material.STONE), emptySet()) shouldContain MineAnchorRole.RAIL
        MineAnchorClassifier.classify(floor(2, Material.POLISHED_ANDESITE), emptySet(), setOf(Material.POLISHED_ANDESITE))
            .apply {
                this shouldContain MineAnchorRole.RAIL
                this shouldContain MineAnchorRole.NEST
                this shouldContain MineAnchorRole.MINER
            }
        MineAnchorClassifier.classify(floor(3, Material.STONE), emptySet(), setOf(Material.POLISHED_ANDESITE))
            .apply {
                this shouldNotContain MineAnchorRole.RAIL
                this shouldContain MineAnchorRole.NEST
                this shouldContain MineAnchorRole.MINER
            }

        val blocked = world.getBlockAt(4, 63, 1).also { it.type = Material.POLISHED_ANDESITE }
        world.getBlockAt(4, 64, 1).type = Material.STONE
        world.getBlockAt(4, 65, 1).type = Material.AIR
        MineAnchorClassifier.classify(blocked, emptySet(), setOf(Material.POLISHED_ANDESITE)).apply {
            this shouldNotContain MineAnchorRole.RAIL
            this shouldNotContain MineAnchorRole.NEST
            this shouldNotContain MineAnchorRole.MINER
        }
    }

    test("an indexed incident role rechecks the live floor, ceiling, rail filter and height limit") {
        val world = paper.server.addSimpleWorld("mine")
        val chunk = world.getChunkAt(-1, 0).also { it.load() }
        val index = MineBlockIndex(paper.createSimplePlugin("LiveFloor"))
        val definition = MineIndexDefinition("test", CuboidActivityRegion(world, "test",
            CuboidBounds(-16, 50, 0, -1, world.maxHeight - 1, 15)), setOf(Material.STONE))
        val floor = WorksitePosition(world.name, -1, 64, 0)
        val top = floor.copy(y = world.maxHeight - 2)
        val roles = MineAnchorRole.entries.toSet()
        index.replaceZone(definition, listOf(chunk), listOf(floor, top).map { MineIndexedTarget(it, roles) })
        val rails = setOf(Material.POLISHED_ANDESITE)
        fun checkRoles(point: WorksitePosition) {
            val block = world.getBlockAt(point.x, point.y, point.z)
            val expected = MineAnchorClassifier.classify(block, emptySet(), rails)
            roles.filter { index.isLiveTarget("test", point, it, rails) }.toSet() shouldBe expected
        }
        for (material in listOf(Material.STONE, Material.POLISHED_ANDESITE, Material.AIR,
            Material.WATER, Material.IRON_BARS, Material.AMETHYST_CLUSTER)) {
            world.getBlockAt(-1, 64, 0).type = material
            for (low in listOf(Material.AIR, Material.STONE)) for (high in listOf(Material.AIR, Material.STONE)) {
                world.getBlockAt(-1, 65, 0).type = low
                world.getBlockAt(-1, 66, 0).type = high
                checkRoles(floor)
            }
        }
        world.getBlockAt(-1, top.y, 0).type = Material.STONE
        checkRoles(top)
        index.isLiveTarget("test", top, MineAnchorRole.MINER) shouldBe false
        world.getBlockAt(-1, 64, 0).type = Material.STONE
        world.getBlockAt(-1, 65, 0).type = Material.AIR
        world.getBlockAt(-1, 66, 0).type = Material.AIR
        index.isLiveTarget("test", floor, MineAnchorRole.RAIL) shouldBe true
        index.isLiveTarget("test", floor, MineAnchorRole.RAIL, rails) shouldBe false
        index.isLiveTarget("test", floor, MineAnchorRole.MINER, rails) shouldBe true
    }

    test("bounded reindex classifies reachable roles and loaded readers never reload a chunk") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val ore = world.getBlockAt(1, 64, 1).also { it.type = Material.IRON_ORE }
        world.getBlockAt(1, 65, 1).type = Material.AIR
        val railFloor = world.getBlockAt(2, 63, 1).also { it.type = Material.STONE }
        world.getBlockAt(2, 64, 1).type = Material.AIR
        world.getBlockAt(2, 65, 1).type = Material.AIR
        val vent = world.getBlockAt(3, 64, 1).also { it.type = Material.COPPER_GRATE }
        val definition = MineIndexDefinition(
            "old_shafts",
            CuboidActivityRegion(world, "test", CuboidBounds(0, 63, 0, 4, 65, 2)),
            setOf(Material.STONE, Material.IRON_ORE),
        )
        val index = MineBlockIndex(paper.createSimplePlugin("MineIndexTest"))
        val tickets = RecordingMineTickets()
        val job = MineReindexJob(definition, index, tickets)

        while (!job.tick(blockBudget = 8).finished) Unit
        index.flushDirty(Int.MAX_VALUE)

        index.targets("old_shafts", MineAnchorRole.MINEABLE) shouldContain WorksitePosition("world", ore.x, ore.y, ore.z)
        index.targets("old_shafts", MineAnchorRole.RAIL) shouldContain WorksitePosition(
            "world", railFloor.x, railFloor.y, railFloor.z,
        )
        index.targets("old_shafts", MineAnchorRole.VENT) shouldContain WorksitePosition("world", vent.x, vent.y, vent.z)
        tickets.retained shouldContainExactly listOf(0 to 0)
        tickets.released shouldContainExactly listOf(0 to 0)

        val rebuilt = MineBlockIndex(paper.createSimplePlugin("MineIndexReadTest"))
        // Different plugin names intentionally prove that an unrelated PDC namespace remains empty.
        rebuilt.reconcileChunk(definition, world.getChunkAt(0, 0))
        rebuilt.targets("old_shafts", MineAnchorRole.MINEABLE) shouldBe emptySet()

        world.unloadChunk(0, 0)
        index.loadedTargets("old_shafts", MineAnchorRole.MINEABLE) shouldBe emptySet()
        world.isChunkLoaded(0, 0) shouldBe false
    }

    test("same namespace rebuild validates durable chunk data atomically") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val ore = world.getBlockAt(1, 64, 1).also { it.type = Material.IRON_ORE }
        val plugin = paper.createSimplePlugin("MineDurableIndexTest")
        val definition = MineIndexDefinition(
            "old_shafts",
            CuboidActivityRegion(world, "test", CuboidBounds(0, 63, 0, 3, 65, 3)),
            setOf(Material.STONE, Material.IRON_ORE),
        )
        val source = MineBlockIndex(plugin)
        val job = MineReindexJob(definition, source, RecordingMineTickets())
        while (!job.tick(16).finished) Unit
        source.flushDirty(Int.MAX_VALUE)

        val rebuilt = MineBlockIndex(plugin)
        rebuilt.reconcileChunk(definition, world.getChunkAt(0, 0))

        rebuilt.targets("old_shafts", MineAnchorRole.MINEABLE) shouldContain WorksitePosition("world", ore.x, ore.y, ore.z)
    }

    test("large indexes round trip through a byte array without the NBT string limit") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val definition = MineIndexDefinition(
            "large_index",
            CuboidActivityRegion(world, "test", CuboidBounds(0, 0, 0, 15, 255, 15)),
            setOf(Material.IRON_ORE),
        )
        val targets = (0 until 4096).map { index ->
            val x = index and 15
            val z = (index shr 4) and 15
            val y = 64 + (index shr 8)
            world.getBlockAt(x, y, z).type = Material.IRON_ORE
            MineIndexedTarget(WorksitePosition("world", x, y, z), setOf(MineAnchorRole.MINEABLE))
        }
        val plugin = paper.createSimplePlugin("MineLargeIndexTest")
        val chunk = world.getChunkAt(0, 0)
        MineBlockIndex(plugin).apply {
            replaceZone(definition, listOf(chunk), targets)
            flushDirty(Int.MAX_VALUE)
        }

        val key = NamespacedKey(plugin, "mine_index_large_index")
        val container = chunk.persistentDataContainer
        container.has(key, PersistentDataType.BYTE_ARRAY) shouldBe true
        container.has(key, PersistentDataType.STRING) shouldBe false
        val encoded = requireNotNull(container.get(key, PersistentDataType.BYTE_ARRAY))
        encoded.size shouldBe 8 + targets.size * 4
        val legacy = targets.joinToString(";") { "${it.position.x},${it.position.y},${it.position.z},MINEABLE" }
        (legacy.toByteArray().size > 65_535) shouldBe true

        val rebuilt = MineBlockIndex(plugin)
        rebuilt.reconcileChunk(definition, chunk)
        rebuilt.targets("large_index", MineAnchorRole.MINEABLE).size shouldBe targets.size
    }

    test("valid legacy string indexes migrate in place during chunk reconciliation") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val ore = world.getBlockAt(1, 64, 1).also { it.type = Material.IRON_ORE }
        val definition = MineIndexDefinition(
            "legacy_index",
            CuboidActivityRegion(world, "test", CuboidBounds(0, 63, 0, 3, 65, 3)),
            setOf(Material.IRON_ORE),
        )
        val plugin = paper.createSimplePlugin("MineLegacyIndexTest")
        val chunk = world.getChunkAt(0, 0)
        val key = NamespacedKey(plugin, "mine_index_legacy_index")
        chunk.persistentDataContainer.set(key, PersistentDataType.STRING, "1,64,1,MINEABLE")

        val rebuilt = MineBlockIndex(plugin)
        rebuilt.reconcileChunk(definition, chunk)
        rebuilt.flushDirty()

        chunk.persistentDataContainer.has(key, PersistentDataType.BYTE_ARRAY) shouldBe true
        chunk.persistentDataContainer.has(key, PersistentDataType.STRING) shouldBe false
        rebuilt.targets("legacy_index", MineAnchorRole.MINEABLE) shouldContain WorksitePosition("world", ore.x, ore.y, ore.z)
    }
    test("updates coalesce per chunk and unchanged blocks do not rewrite the index") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        world.getChunkAt(1, 0).load()
        val plugin = paper.createSimplePlugin("MineCoalescedIndexTest")
        val definition = MineIndexDefinition("coalesced", CuboidActivityRegion(world, "test",
            CuboidBounds(0, 63, 0, 31, 80, 15)), setOf(Material.IRON_ORE))
        val index = MineBlockIndex(plugin)
        val first = world.getBlockAt(2, 64, 2).also { it.type = Material.IRON_ORE }
        val second = world.getBlockAt(3, 64, 2).also { it.type = Material.IRON_ORE }
        val otherChunk = world.getBlockAt(18, 64, 2).also { it.type = Material.IRON_ORE }
        repeat(32) { index.refreshBlock(definition, first) }
        index.refreshBlock(definition, second)
        index.refreshBlock(definition, otherChunk)
        index.contains("coalesced", first, MineAnchorRole.MINEABLE) shouldBe true
        index.flushDirty() shouldBe 1
        index.flushDirty() shouldBe 1
        index.flushDirty() shouldBe 0
        index.refreshBlock(definition, first)
        index.flushDirty() shouldBe 0
        first.type = Material.AIR
        index.refreshBlock(definition, first)
        index.contains("coalesced", first, MineAnchorRole.MINEABLE) shouldBe false
        index.contains("coalesced", second, MineAnchorRole.MINEABLE) shouldBe true
        index.flushChunk(first.chunk)
        index.flushDirty() shouldBe 0
        val rebuilt = MineBlockIndex(plugin)
        rebuilt.reconcileChunk(definition, first.chunk)
        rebuilt.contains("coalesced", first, MineAnchorRole.MINEABLE) shouldBe false
        rebuilt.contains("coalesced", second, MineAnchorRole.MINEABLE) shouldBe true
    }

    test("classification at build and chunk boundaries never loads a neighboring chunk") {
        val world = paper.server.addSimpleWorld("world")
        world.getChunkAt(0, 0).load()
        val edge = world.getBlockAt(15, world.minHeight, 15).also { it.type = Material.IRON_ORE }
        world.unloadChunk(1, 0)
        world.unloadChunk(0, 1)
        MineAnchorClassifier.classify(edge, setOf(Material.IRON_ORE)) shouldContain MineAnchorRole.MINEABLE
        world.isChunkLoaded(1, 0) shouldBe false
        world.isChunkLoaded(0, 1) shouldBe false
    }

    test("corrupt persisted payload removes the old cached target without overwriting evidence") {
        val world = paper.server.addSimpleWorld("world")
        val chunk = world.getChunkAt(0, 0).also { it.load() }
        val plugin = paper.createSimplePlugin("MineCorruptIndexTest")
        val definition = MineIndexDefinition("corrupt", CuboidActivityRegion(world, "test",
            CuboidBounds(0, 63, 0, 15, 80, 15)), setOf(Material.IRON_ORE))
        val ore = world.getBlockAt(3, 64, 3).also { it.type = Material.IRON_ORE }
        val index = MineBlockIndex(plugin)
        index.refreshBlock(definition, ore)
        index.flushDirty()
        val key = NamespacedKey(plugin, "mine_index_corrupt")
        val corrupt = byteArrayOf(0x4d, 0x49, 99)
        chunk.persistentDataContainer.set(key, PersistentDataType.BYTE_ARRAY, corrupt)
        index.reconcileChunk(definition, chunk)
        index.contains("corrupt", ore, MineAnchorRole.MINEABLE) shouldBe false
        chunk.persistentDataContainer.get(key, PersistentDataType.BYTE_ARRAY)?.contentEquals(corrupt) shouldBe true
    }

    test("verified boundary anchors survive a missing neighbor and become live when it loads") {
        val world = paper.server.addSimpleWorld("world")
        val chunk = world.getChunkAt(0, 0).also { it.load() }
        world.getChunkAt(1, 0).load()
        val plugin = paper.createSimplePlugin("MineBoundaryIndexTest")
        val definition = MineIndexDefinition("boundary", CuboidActivityRegion(world, "test",
            CuboidBounds(0, 63, 0, 31, 80, 15)), setOf(Material.IRON_ORE))
        val ore = world.getBlockAt(15, 64, 7).also { it.type = Material.IRON_ORE }
        listOf(org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.DOWN,
            org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH,
            org.bukkit.block.BlockFace.WEST).forEach { ore.getRelative(it).type = Material.STONE }
        world.getBlockAt(16, 64, 7).type = Material.AIR
        val index = MineBlockIndex(plugin)
        index.refreshBlock(definition, ore)
        index.flushDirty()
        world.unloadChunk(1, 0)
        index.reconcileChunk(definition, chunk)
        index.contains("boundary", ore, MineAnchorRole.SUPPORT) shouldBe true
        val position = WorksitePosition(world.name, ore.x, ore.y, ore.z)
        index.isLiveTarget("boundary", position, MineAnchorRole.SUPPORT) shouldBe false
        world.isChunkLoaded(1, 0) shouldBe false
        world.getChunkAt(1, 0).load()
        index.isLiveTarget("boundary", position, MineAnchorRole.SUPPORT) shouldBe true
    }

})

private class RecordingMineTickets : MineChunkTicket {
    val retained = mutableListOf<Pair<Int, Int>>()
    val released = mutableListOf<Pair<Int, Int>>()

    override fun retain(chunk: org.bukkit.Chunk): Boolean = true.also { retained += chunk.x to chunk.z }
    override fun release(chunk: org.bukkit.Chunk) { released += chunk.x to chunk.z }
}
