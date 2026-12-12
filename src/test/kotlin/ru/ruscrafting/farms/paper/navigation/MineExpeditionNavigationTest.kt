package ru.ruscrafting.farms.paper.navigation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.Chunk
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.WorldBorder
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause
import org.bukkit.util.BoundingBox
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.UUID
import java.util.concurrent.CompletableFuture

class MineExpeditionNavigationTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    test("the shortcut respects the mine permission and waits for readiness") {
        val scene = NavigationScene()
        with(scene) {
            navigation.route(player) shouldBe activeGate.route
            every { travel.canAccess(player, ActivityKind.MINE) } returns false
            navigation.route(player) shouldBe null
            navigation.go(player)
            verify(exactly = 1) { player.sendActionBar(notice("route-idle")) }

            every { travel.canAccess(player, ActivityKind.MINE) } returns true
            every { player.gameMode } returns GameMode.SPECTATOR
            navigation.route(player) shouldBe null
            every { player.gameMode } returns GameMode.SURVIVAL
            activeGate = activeGate.copy(route = activeGate.route.copy(ready = false))
            navigation.route(player) shouldBe activeGate.route
            navigation.go(player)
            verify(exactly = 1) { player.sendActionBar(notice("preparing")) }
            verify(exactly = 0) { player.teleport(any<Location>(), TeleportCause.PLUGIN) }
        }
    }

    test("the gate approach uses block centers, stays on the same level and faces the frame") {
        val scene = NavigationScene()
        val surface = Location(scene.mine, 15.75, 111.0, 20.25, 90f, 20f)
        val candidates = MineExpeditionNavigation.candidates(surface)

        candidates.map(Location::getX) shouldBe listOf(12.5, 13.5, 18.5, 17.5)
        candidates.all { it.world === scene.mine && it.y == 111.0 && it.z == 20.5 && it.pitch == 0f } shouldBe true
        for (candidate in candidates) {
            val towardFrame = surface.toVector().subtract(candidate.toVector()).normalize()
            candidate.direction.dot(towardFrame) shouldBe (1.0 plusOrMinus 1e-6)
        }
    }

    test("a dangerous front landing falls back to safe ground beside the portal") {
        val scene = NavigationScene()
        with(scene) {
            setFloor(front, Material.MAGMA_BLOCK)
            val second = Location(mine, 29.5, 111.0, 49.5)
            setFloor(second)
            setBlock(second, Material.LIGHT)

            navigation.go(player, activeGate.route)
            position.toVector() shouldBe second.toVector()
            (position.direction.z < 0.0) shouldBe true
            verify(exactly = 1) { player.teleport(any<Location>(), TeleportCause.PLUGIN) }
            verify(exactly = 1) { player.sendActionBar(notice("route-arrived")) }
            verify(exactly = 0) { mine.getChunkAtAsync(any<Int>(), any<Int>(), any<Boolean>()) }
        }
    }

    test("a loaded rear landing is usable across a chunk boundary") {
        val scene = NavigationScene()
        with(scene) {
            frontUnloaded = true
            val rear = Location(mine, 29.5, 111.0, 44.5)
            setFloor(rear)

            navigation.go(player, activeGate.route)
            position.toVector() shouldBe rear.toVector()
            verify(exactly = 0) { mine.getChunkAtAsync(any<Int>(), any<Int>(), any<Boolean>()) }
            verify(exactly = 1) { player.sendActionBar(notice("route-arrived")) }
        }
    }

    test("safe landing needs full support, open space, a loaded chunk and permitted coordinates") {
        val scene = NavigationScene()
        with(scene) {
            setFloor(front)
            MineExpeditionNavigation.safe(front, region) shouldBe true
            setBlock(front.clone().add(0.0, 1.0, 0.0), Material.STONE)
            MineExpeditionNavigation.safe(front, region) shouldBe false
            setBlock(front.clone().add(0.0, 1.0, 0.0), Material.AIR)
            setBlock(front, Material.WATER)
            MineExpeditionNavigation.safe(front, region) shouldBe false
            setBlock(front, Material.AIR)
            setFloor(front, Material.STONE_SLAB, maximumY = 110.5)
            MineExpeditionNavigation.safe(front, region) shouldBe false
            setFloor(front)
            borderOpen = false
            MineExpeditionNavigation.safe(front, region) shouldBe false
            borderOpen = true
            val narrower = CuboidActivityRegion(mine, "mine", CuboidBounds(0, 64, 0, 87, 139, 49))
            MineExpeditionNavigation.safe(front, narrower) shouldBe false
            frontUnloaded = true
            MineExpeditionNavigation.safe(front, region) shouldBe false
        }
    }

    test("a chunk load leads to the portal when the same expedition is still active") {
        val scene = NavigationScene()
        with(scene) {
            startLoading()
            position.add(4.0, 0.0, 0.0)
            finishLoading()
            position.toVector() shouldBe front.toVector()
            verify(exactly = 1) { tasks.runSync(token, any()) }
            verify(exactly = 1) { player.sendActionBar(notice("route-arrived")) }
        }
    }

    test("a prepared trip is cancelled when the current expedition nonce changes") {
        val scene = NavigationScene()
        with(scene) {
            startLoading()
            activeGate = activeGate.copy(route = activeGate.route.copy(nonce = activeGate.route.nonce + 1))
            finishLoading()
            verify(exactly = 0) { player.teleport(any<Location>(), TeleportCause.PLUGIN) }
            verify(exactly = 1) { player.sendActionBar(notice("route-expired")) }
        }
    }

    test("waiting for a chunk never pulls a player back after moving beyond four blocks or changing worlds") {
        val moved = NavigationScene()
        with(moved) {
            startLoading()
            position.add(4.01, 0.0, 0.0)
            finishLoading()
            verify(exactly = 0) { player.teleport(any<Location>(), TeleportCause.PLUGIN) }
        }

        val switched = NavigationScene()
        with(switched) {
            startLoading()
            position.world = mine
            finishLoading()
            verify(exactly = 0) { player.teleport(any<Location>(), TeleportCause.PLUGIN) }
        }
    }

    test("a refused teleport and a failed chunk load send feedback without claiming arrival") {
        val refused = NavigationScene()
        with(refused) {
            setFloor(front)
            every { player.teleport(any<Location>(), TeleportCause.PLUGIN) } returns false
            navigation.go(player)
            verify(exactly = 1) { player.sendMessage(travelFailed) }
            verify(exactly = 0) { player.sendActionBar(notice("route-arrived")) }
        }

        val failed = NavigationScene()
        with(failed) {
            startLoading()
            chunkLoad.completeExceptionally(IllegalStateException("chunk unavailable"))
            verify(exactly = 1) { player.sendMessage(travelFailed) }
            verify(exactly = 0) { player.teleport(any<Location>(), TeleportCause.PLUGIN) }
        }
    }
})

private class NavigationScene {
    private val lobby = mockk<World>()
    val mine = mockk<World>()
    val player = mockk<Player>(relaxUnitFun = true)
    val travel = mockk<ActivityTravelService>()
    val token = mockk<RuntimeTaskSupervisor.Token>()
    val tasks = mockk<WorksiteTaskPort>()
    val region = CuboidActivityRegion(mine, "mine", CuboidBounds(0, 64, 0, 87, 139, 87))
    val front = Location(mine, 29.5, 111.0, 50.5)
    val chunkLoad = CompletableFuture<Chunk>()
    val travelFailed = Component.text("travel failed")
    var position = Location(lobby, 10.5, 70.0, 10.5)
    var activeGate = MineExpeditionGate(
        MineExpeditionRoute("old_shafts", 4, 17, MineExpeditionKind.LAST_DESCENT, ready = true),
        Location(mine, 29.0, 111.0, 47.5),
        region,
    )
    var frontUnloaded = false
    var borderOpen = true

    private val blocks = mutableMapOf<Triple<Int, Int, Int>, Block>()
    private val air = mockk<Block> { every { type } returns Material.AIR }
    private val access = mockk<WorksiteAccessPort>()
    private val locale = mockk<ArcFarmsLocale>()
    val navigation = MineExpeditionNavigation(MineExpeditionGates { activeGate }, travel, access, tasks, locale)

    init {
        val id = UUID.randomUUID()
        val border = mockk<WorldBorder>()
        every { player.uniqueId } returns id
        every { player.location } answers { position.clone() }
        every { player.world } answers { position.world }
        every { player.isOnline } returns true
        every { player.isDead } returns false
        every { player.isInsideVehicle } returns false
        every { player.gameMode } returns GameMode.SURVIVAL
        every { player.teleport(any<Location>(), TeleportCause.PLUGIN) } answers {
            position = firstArg<Location>().clone()
            true
        }
        every { travel.canNavigate(ActivityKind.MINE) } returns true
        every { travel.canAccess(player, ActivityKind.MINE) } returns true
        every { access.isOperational() } returns true
        every { access.isAdminEditing(player) } returns false
        every { access.allowInteraction("expedition-approach:$id", 2_000L) } returns true
        every { tasks.lifecycleToken() } returns token
        every { tasks.runSync(token, any()) } answers {
            secondArg<() -> Unit>().invoke()
            true
        }
        every { mine.minHeight } returns -64
        every { mine.maxHeight } returns 320
        every { mine.worldBorder } returns border
        every { border.isInside(any<Location>()) } answers { borderOpen }
        every { mine.isChunkLoaded(any<Int>(), any<Int>()) } answers {
            !frontUnloaded || firstArg<Int>() != 1 || secondArg<Int>() != 3
        }
        every { mine.getChunkAtAsync(1, 3, false) } returns chunkLoad
        every { mine.getBlockAt(any<Int>(), any<Int>(), any<Int>()) } answers {
            blocks[Triple(firstArg<Int>(), secondArg<Int>(), thirdArg<Int>())] ?: air
        }
        every { mine.getBlockAt(any<Location>()) } answers {
            val location = firstArg<Location>()
            mine.getBlockAt(location.blockX, location.blockY, location.blockZ)
        }
        every { locale.render(MessageKey.TRAVEL_PREPARING, player) } returns Component.text("loading")
        every { locale.render(MessageKey.TRAVEL_FAILED, player) } returns travelFailed
        every { locale.renderPath(any<String>(), player) } answers {
            Component.text(firstArg<String>())
        }
    }

    fun notice(key: String) = Component.text("mine.expedition.$key")

    fun setBlock(at: Location, material: Material, maximumY: Double = at.y + 1.0) {
        val x = at.blockX
        val y = at.blockY
        val z = at.blockZ
        blocks[Triple(x, y, z)] = mockk<Block> {
            every { type } returns material
            every { boundingBox } returns BoundingBox(x.toDouble(), y.toDouble(), z.toDouble(), x + 1.0, maximumY, z + 1.0)
        }
    }

    fun setFloor(at: Location, material: Material = Material.STONE, maximumY: Double = at.y) {
        setBlock(at.clone().subtract(0.0, 1.0, 0.0), material, maximumY)
    }

    fun startLoading() {
        setFloor(front)
        frontUnloaded = true
        navigation.go(player, activeGate.route)
        verify(exactly = 1) { mine.getChunkAtAsync(1, 3, false) }
        verify(exactly = 0) { player.teleport(any<Location>(), TeleportCause.PLUGIN) }
    }

    fun finishLoading() {
        frontUnloaded = false
        chunkLoad.complete(mockk<Chunk>())
    }
}
