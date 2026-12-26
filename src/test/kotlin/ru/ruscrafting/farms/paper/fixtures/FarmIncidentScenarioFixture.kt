package ru.ruscrafting.farms.paper.fixtures

import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BlockFace
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.Mob
import org.bukkit.entity.Player
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.ArcFarmsState
import ru.ruscrafting.farms.domain.EngineResult
import ru.ruscrafting.farms.domain.FarmShiftEvent
import ru.ruscrafting.farms.domain.FarmDeliveryRoute
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmProcessingLayout
import ru.ruscrafting.farms.domain.FarmRouteKeys
import ru.ruscrafting.farms.domain.FarmRouteState
import ru.ruscrafting.farms.domain.FarmRules
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.ArcFarmsMenuPlatform
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.FarmNightShiftController
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.WorksiteRuntimePort
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.farm.admin.FarmRouteAdminService
import ru.ruscrafting.farms.paper.farm.incident.fire.barnInteriorBounds
import ru.ruscrafting.farms.paper.farm.incident.fire.installBarnInterior
import ru.ruscrafting.farms.paper.farm.incident.fire.FarmBarnFireIncident
import ru.ruscrafting.farms.paper.farm.incident.action.FarmActionIncidentController
import ru.ruscrafting.farms.paper.farm.incident.processing.FarmProcessingIncident
import ru.ruscrafting.farms.paper.farm.incident.processing.FarmProcessingSceneRole
import ru.ruscrafting.farms.paper.farm.incident.route.FarmFoodDeliveryIncident
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.platform.FarmMobNavigation
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItemController
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItemOwner
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.persistence.ArcFarmsStateRepository
import ru.ruscrafting.farms.persistence.FarmRouteRepository
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class FarmIncidentWorld : WorldMock() {
    var entityScans = 0
        private set

    override fun getEntities(): List<Entity> {
        entityScans++
        return super.getEntities()
    }
}

/** Shared full-world fixture for multi-stage farm incident scenarios. */
internal class FarmIncidentScenarioFixture private constructor(
    val paper: MockBukkitTestRuntime,
    val world: FarmIncidentWorld,
    val plugin: Plugin,
    val settings: ArcFarmsConfig,
    val locale: ArcFarmsLocale,
    val zone: FarmZoneSettings,
    val port: WorksiteRuntimePort,
    val night: FarmNightShiftController,
    val processingPoint: FarmPointPosition,
    val barnPoint: FarmPointPosition,
    private val fixtureRoot: Path,
    private val stateRoot: Path,
    private val routeRepository: FarmRouteRepository,
    private val delayedTasks: MutableList<DelayedTask>,
) : AutoCloseable {
    private val menuPlatform by lazy {
        Files.createDirectories(plugin.dataFolder.toPath())
        Files.copy(
            fixtureRoot.resolve("config/config.yml"),
            plugin.dataFolder.toPath().resolve("config.yml"),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        val yaml = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(plugin.dataFolder.toPath().resolve("config.yml").toFile())
        yaml.set("ui.menu-presentation", "INVENTORY")
        yaml.save(plugin.dataFolder.toPath().resolve("config.yml").toFile())
        ArcFarmsMenuPlatform(plugin)
    }
    data class AppliedTransition(
        val actor: Player?,
        val result: EngineResult<FarmShiftState, FarmShiftEvent>,
    )

    data class DelayedTask(
        val delayTicks: Long,
        val task: () -> Unit,
    )

    val transitions = mutableListOf<AppliedTransition>()
    val raidRiderVisibilityEvents = mutableListOf<Triple<java.util.UUID, java.util.UUID, Boolean>>()
    val raidNavigationMoves = mutableListOf<Triple<java.util.UUID, Location, Double>>()

    // Packet visuals are not Bukkit entities; keep their handles live so bounded
    // scene creation can progress to the native interaction targets.
    val displays = mockk<PaperPacketDisplays>(relaxed = true).apply {
        every { spawnBlock(any(), any()) } answers {
            val at = firstArg<Location>().clone()
            mockk<PacketBlockDisplay>(relaxed = true) {
                every { isValid } returns true
                every { location } answers { at.clone() }
            }
        }
        every { spawnItem(any(), any()) } answers {
            val at = firstArg<Location>().clone()
            mockk<PacketItemDisplay>(relaxed = true) {
                every { isValid } returns true
                every { location } answers { at.clone() }
            }
        }
        every { spawnText(any(), any()) } answers { mockFarmPacketTextDisplay(firstArg()) }
    }

    private val processingRoleKey = NamespacedKey(plugin, "farm_processing_role")
    private val processingIndexKey = NamespacedKey(plugin, "farm_processing_index")
    private val transitionSink = FarmTransitionSink { runtime, result, actor ->
        transitions += AppliedTransition(actor, result)
        if (result.accepted) runtime.state = result.state
    }

    fun runtime(
        state: FarmShiftState,
        bounds: CuboidBounds = CuboidBounds(0, 0, 0, 63, 128, 63),
    ): FarmRuntime {
        val orders = zone.orders.map { configured ->
            FarmOrder(
                id = configured.id,
                required = configured.required,
                rarity = configured.rarity,
                careTypes = configured.careTypes,
                incidentTypes = configured.incidentTypes,
                customerType = configured.customerType,
                cartLoadMaterial = configured.cartLoadMaterial,
                cartLoadCustomModelData = configured.cartLoadCustomModelData,
            )
        }
        return FarmRuntime(
            settings = zone,
            region = CuboidActivityRegion(world, "scenario_farm", bounds),
            orders = orders.associateBy(FarmOrder::id),
            orderList = orders,
            rules = FarmRules(listOf(50), 1, 1_000L),
            state = state,
        )
    }

    fun processing(): FarmProcessingIncident = FarmProcessingIncident(
        plugin = plugin,
        settings = { settings },
        locale = locale,
        debug = ArcFarmsDebug({ false }) {},
        access = port,
        audience = port,
        state = port,
        configuredPoint = { zoneId, kind ->
            if (zoneId == zone.id && kind == FarmPointKind.PROCESSING) processingPoint else null
        },
        transitions = transitionSink,
        blockPassability = MockBukkitFarmBlockPassability,
        textDisplays = MockBukkitFarmTextDisplays,
        displays = displays,
    )

    fun barnFire(): FarmBarnFireIncident = FarmBarnFireIncident(
        settings = { settings },
        debug = ArcFarmsDebug({ false }) {},
        access = port,
        audience = port,
        state = port,
        points = FarmPointProvider { runtime, kind ->
            check(runtime.settings.id == zone.id)
            check(kind == FarmPointKind.PEN)
            barnPoint
        },
        transitions = transitionSink,
        blockPassability = MockBukkitFarmBlockPassability,
        displays = displays,
    ).also {
        installBarnInterior(world)
    }

    fun channels(
        runtime: FarmRuntime,
        beds: List<ru.ruscrafting.farms.domain.FarmPlotPosition>,
        irrigation: FarmPointPosition,
    ): FarmSpecialIncidentController {
        val registry = mockk<FarmBlockRegistry>(relaxed = true)
        every { registry.beds(zone.id) } returns beds.toSet()
        every { registry.fixedCrops(zone.id) } returns emptySet()
        lateinit var controller: FarmSpecialIncidentController
        val serviceItems = WorksiteServiceItemController(plugin, object : WorksiteServiceItemOwner {
            override fun isActive(identity: ServiceItemIdentity): Boolean = controller.isServiceItemActive(identity)
            override fun release(playerId: java.util.UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
                controller.releaseServiceItem(playerId, identity, reason)
            }
        })
        controller = FarmSpecialIncidentController(
            plugin = plugin,
            settings = { settings },
            locale = locale,
            debug = ArcFarmsDebug({ false }) {},
            access = port,
            audience = port,
            state = port,
            tasks = port,
            serviceItems = serviceItems,
            ledger = FarmBlockLedger(plugin),
            registry = registry,
            beds = FarmIncidentBedProvider { candidate ->
                check(candidate === runtime)
                beds.toSet()
            },
            points = FarmPointProvider { candidate, kind ->
                check(candidate === runtime)
                check(kind == FarmPointKind.IRRIGATION || kind == FarmPointKind.RECEIVING)
                irrigation
            },
            transitions = transitionSink,
            runtimes = { listOf(runtime) },
            clock = System::currentTimeMillis,
            nightShift = night,
            menus = menuPlatform,
            displays = displays,
        )
        return controller
    }

    val raidDebrisVisuals = RecordingFarmRaidDebrisVisuals()

    fun actions(
        runtime: FarmRuntime,
        beds: Set<ru.ruscrafting.farms.domain.FarmPlotPosition>,
        receiving: FarmPointPosition,
        rival: FarmPointPosition,
        portal: FarmPointPosition = receiving,
        random: java.util.random.RandomGenerator = java.util.Random(1L),
        flightSpace: ru.ruscrafting.farms.paper.platform.FarmRaidFlightSpace =
            ru.ruscrafting.farms.paper.platform.PaperFarmRaidFlightSpace,
    ): FarmActionIncidentController {
        every { port.callSync<Any?>(any(), any()) } answers {
            runCatching(secondArg<() -> Any?>()).fold(
                { CompletableFuture.completedFuture(it) }, { CompletableFuture.failedFuture(it) },
            )
        }
        every { port.capture(any(), any(), any()) } answers {
            val current = secondArg<() -> Boolean>()
            val step = thirdArg<() -> Boolean>()
            var remaining = beds.size + 1
            while (current() && !step()) check(--remaining > 0)
            if (current()) CompletableFuture.completedFuture(Unit)
            else CompletableFuture.failedFuture(java.util.concurrent.CancellationException("Test incident changed"))
        }
        lateinit var controller: FarmActionIncidentController
        val serviceItems = WorksiteServiceItemController(plugin, object : WorksiteServiceItemOwner {
            override fun isActive(identity: ServiceItemIdentity): Boolean = controller.isActive(identity)
            override fun release(playerId: java.util.UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
                controller.release(playerId, identity, reason)
            }
        })
        val pointProvider = object : FarmPointProvider {
            override fun resolve(candidate: FarmRuntime, kind: FarmPointKind): FarmPointPosition {
                check(candidate === runtime)
                return when (kind) {
                    FarmPointKind.RECEIVING -> receiving
                    FarmPointKind.RIVAL_FARM -> rival
                    FarmPointKind.FOOD_DELIVERY_PORTAL -> portal
                    else -> error("Unexpected action-incident point $kind")
                }
            }

            override fun configured(candidate: FarmRuntime, kind: FarmPointKind): FarmPointPosition? {
                check(candidate === runtime)
                return rival.takeIf { kind == FarmPointKind.RIVAL_FARM }
            }
        }
        controller = FarmActionIncidentController(
            plugin = plugin,
            settings = { settings },
            locale = locale,
            debug = ArcFarmsDebug({ false }) {},
            access = port,
            audience = port,
            state = port,
            tasks = port,
            serviceItems = serviceItems,
            ledger = FarmBlockLedger(plugin),
            beds = FarmIncidentBedProvider { candidate ->
                check(candidate === runtime)
                beds
            },
            points = pointProvider,
            transitions = transitionSink,
            runtimes = { listOf(runtime) },
            entityRayTrace = MockBukkitFarmEntityRayTrace,
            mobDespawns = MockBukkitFarmMobDespawns,
            mobNavigation = object : FarmMobNavigation {
                override fun moveTo(mob: Mob, target: org.bukkit.entity.Entity, speed: Double) = true

                override fun moveTo(mob: Mob, target: Location, speed: Double): Boolean {
                    raidNavigationMoves += Triple(mob.uniqueId, target.clone(), speed)
                    return true
                }
            },
            riderVisibility = { player, ghast, hidden ->
                raidRiderVisibilityEvents += Triple(player.uniqueId, ghast.uniqueId, hidden)
            },
            seatMovement = MockBukkitFarmRivalRaidSeatMovement,
            flightSpace = flightSpace,
            textDisplays = MockBukkitFarmTextDisplays,
            nightShift = night,
            debrisVisuals = raidDebrisVisuals,
            random = random,
            displays = displays,
            viewerParticles = io.mockk.mockk(relaxed = true),
        )
        return controller
    }

    fun foodDelivery(
        runtime: FarmRuntime,
        points: List<FarmPointPosition>,
        chunkLoader: ru.ruscrafting.farms.paper.platform.FarmRouteChunkLoader = MockBukkitFarmRouteChunkLoader,
    ): FarmFoodDeliveryIncident {
        routeRepository.saveBlocking(
            FarmRouteState(
                routes = mapOf(FarmRouteKeys.encode(zone.id, FarmRouteKeys.DEFAULT_NAME) to FarmDeliveryRoute(points)),
            ),
        )
        val routes = FarmRouteAdminService(
            repository = routeRepository,
            debug = ArcFarmsDebug({ false }) {},
            port = port,
            runtimes = { listOf(runtime) },
        )
        return FarmFoodDeliveryIncident(
            chunkLoader = chunkLoader,
            plugin = plugin,
            settings = { settings },
            locale = locale,
            debug = ArcFarmsDebug({ false }) {},
            access = port,
            audience = port,
            state = port,
            tasks = port,
            routes = routes,
            points = FarmPointProvider { _, kind ->
                check(kind == FarmPointKind.FOOD_DELIVERY_PORTAL)
                FarmPointPosition(world.name, 12.5, 65.0, 12.5)
            },
            transitions = transitionSink,
            random = java.util.Random(7),
            night = night,
            entityRayTrace = MockBukkitFarmEntityRayTrace,
            blockPassability = MockBukkitFarmBlockPassability,
            mobDespawns = MockBukkitFarmMobDespawns,
            vehiclePassengers = MockBukkitFarmVehiclePassengers,
            textDisplays = MockBukkitFarmTextDisplays,
            displays = displays,
            viewerParticles = io.mockk.mockk(relaxed = true),
        )
    }

    fun runDelayedTasks(): List<Long> = delayedTasks.toList().also {
        delayedTasks.clear()
        it.forEach { delayed -> delayed.task() }
    }.map(DelayedTask::delayTicks)

    /** Keep the actual worker operation and its future pending until the test executes it. */
    fun deferCompute(): MutableList<() -> Unit> {
        val pending = mutableListOf<() -> Unit>()
        every { port.compute<Any?>(any()) } answers {
            val task = firstArg<() -> Any?>()
            val completion = CompletableFuture<Any?>()
            pending += {
                runCatching(task).fold(completion::complete, completion::completeExceptionally)
                Unit
            }
            completion
        }
        return pending
    }

    fun persistAndReload(runtime: FarmRuntime): FarmRuntime {
        ArcFarmsStateRepository(stateRoot).use { repository ->
            repository.saveBlocking(ArcFarmsState(farms = mapOf(zone.id to runtime.state)))
        }
        val restored = ArcFarmsStateRepository(stateRoot).use { repository ->
            repository.load().farms.getValue(zone.id)
        }
        return runtime(restored)
    }

    fun processingInteraction(
        controller: FarmProcessingIncident,
        runtime: FarmRuntime,
        role: FarmProcessingSceneRole,
        index: Int? = null,
    ): Interaction {
        repeat(12) {
            controller.ensure(runtime)
            findProcessingInteraction(role, index)?.let { return it }
        }
        error("Processing interaction $role/$index was not created")
    }

    fun clickProcessing(
        controller: FarmProcessingIncident,
        runtime: FarmRuntime,
        player: PlayerMock,
        role: FarmProcessingSceneRole,
        index: Int? = null,
        horizontalOffset: Double = 0.0,
    ) {
        val interaction = processingInteraction(controller, runtime, role, index)
        player.teleport(interaction.location.clone().add(horizontalOffset, 0.0, 0.0))
        val event = PlayerInteractEntityEvent(player, interaction, EquipmentSlot.HAND)
        check(controller.interact(event, listOf(runtime))) { "Processing interaction was not routed" }
        check(event.isCancelled) { "Processing interaction must be cancelled" }
    }

    fun deliverProcessingCargo(
        controller: FarmProcessingIncident,
        runtime: FarmRuntime,
        player: PlayerMock,
        raw: Boolean,
        tick: Long,
    ) {
        val layout = FarmProcessingLayout.create(processingPoint)
        val target = if (raw) layout.inputDrop else layout.outputPallet
        player.teleport(location(target))
        controller.update(listOf(runtime), tick)
        controller.ensure(runtime)
    }

    fun sprayFire(controller: FarmBarnFireIncident, runtime: FarmRuntime, player: PlayerMock, index: Int) {
        val point = requireNotNull(runtime.state.specialIncident).points[index]
        val target = location(point).add(0.0, 0.55, 0.0)
        player.inventory.setItemInMainHand(ItemStack(Material.PAPER))
        val origin = Location(world, target.x.coerceIn(40.5, 57.5), 65.0, 42.5)
        origin.direction = target.toVector().subtract(origin.clone().add(0.0, player.eyeHeight, 0.0).toVector()).normalize()
        player.teleport(origin)
        val event = PlayerInteractEvent(
            player,
            Action.RIGHT_CLICK_AIR,
            player.inventory.itemInMainHand,
            null,
            BlockFace.SELF,
            EquipmentSlot.HAND,
        )
        check(controller.spray(event, runtime)) { "Barn-fire spray was not routed" }
        check(event.isCancelled) { "Barn-fire spray must be cancelled" }
    }

    fun location(point: FarmPointPosition): Location =
        Location(world, point.x, point.y, point.z, point.yaw, point.pitch)

    override fun close() {
        try {
            routeRepository.close()
        } finally {
            try {
                paper.close()
            } finally {
                fixtureRoot.toFile().deleteRecursively()
            }
        }
    }

    private fun findProcessingInteraction(role: FarmProcessingSceneRole, index: Int?): Interaction? =
        world.entities.asSequence().filterIsInstance<Interaction>().firstOrNull { entity ->
            val data = entity.persistentDataContainer
            data.get(processingRoleKey, PersistentDataType.STRING) == role.name &&
                (index == null || data.get(processingIndexKey, PersistentDataType.INTEGER) == index)
        }

    companion object {
        fun open(): FarmIncidentScenarioFixture {
            val paper = MockBukkitTestRuntime.open()
            val world = FarmIncidentWorld().apply { name = "sp11" }
            paper.server.addWorld(world)
            for (chunkX in 0..3) for (chunkZ in 0..3) world.getChunkAt(chunkX, chunkZ).load()
            for (x in 0..63) for (z in 0..63) world.getBlockAt(x, 64, z).type = Material.STONE

            val plugin = paper.createSimplePlugin("FarmIncidentScenario")
            val night = FarmNightShiftController(plugin)
            val fixtureRoot = Files.createTempDirectory("arcfarms-incident-scenario")
            val resourceRoot = copyResources(fixtureRoot.resolve("config"))
            val settings = ArcFarmsConfig.inspect(resourceRoot)
            val zone = settings.farms.single { it.id == "communal_farm" }.let {
                it.copy(barnFire = it.barnFire.copy(interior = barnInteriorBounds))
            }
            val port = mockk<WorksiteRuntimePort>(relaxed = true)
            val delayedTasks = mutableListOf<DelayedTask>()
            every { port.hasAccess(any(), any()) } returns true
            every { port.allowInteraction(any(), any()) } returns true
            every { port.players(any()) } answers { paper.server.onlinePlayers.toList() }
            every { port.isAdminEditing(any()) } returns false
            every { port.isAdminInspecting(any()) } returns false
            every { port.persistAsync() } returns CompletableFuture.completedFuture(Unit)
            every { port.compute<Any?>(any()) } answers {
                runCatching(firstArg<() -> Any?>()).fold(
                    { CompletableFuture.completedFuture(it) },
                    { CompletableFuture.failedFuture(it) },
                )
            }
            every { port.runLater(any(), any()) } answers {
                delayedTasks += DelayedTask(firstArg(), secondArg())
                true
            }

            val routeRepository = FarmRouteRepository(fixtureRoot.resolve("routes"))

            return FarmIncidentScenarioFixture(
                paper = paper,
                world = world,
                plugin = plugin,
                settings = settings,
                locale = ArcFarmsLocale(resourceRoot) { settings },
                zone = zone,
                port = port,
                night = night,
                processingPoint = FarmPointPosition(world.name, 18.5, 65.0, 18.5, 0f, 0f),
                barnPoint = FarmPointPosition(world.name, 46.5, 65.0, 46.5, 0f, 0f),
                fixtureRoot = fixtureRoot,
                stateRoot = fixtureRoot.resolve("state"),
                routeRepository = routeRepository,
                delayedTasks = delayedTasks,
            )
        }

        private fun copyResources(root: Path): Path {
            Files.createDirectories(root.resolve("lang"))
            listOf("config.yml", "lang/ru.yml", "lang/en.yml").forEach { name ->
                val input = requireNotNull(FarmIncidentScenarioFixture::class.java.classLoader.getResourceAsStream(name)) {
                    "Missing test resource $name"
                }
                input.use { Files.copy(it, root.resolve(name)) }
            }
            return root
        }
    }
}

internal fun mockFarmPacketTextDisplay(location: Location): PacketTextDisplay {
    val at = location.clone()
    return mockk(relaxed = true) {
        every { isValid } returns true
        every { this@mockk.location } answers { at.clone() }
        every { transformation } answers { Transformation(Vector3f(), Quaternionf(), Vector3f(1f), Quaternionf()) }
    }
}
