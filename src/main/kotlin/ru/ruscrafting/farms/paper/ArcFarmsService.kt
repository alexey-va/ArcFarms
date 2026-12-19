package ru.ruscrafting.farms.paper

import io.papermc.paper.event.entity.EntityLoadCrossbowEvent
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityTargetLivingEntityEvent
import org.bukkit.event.entity.EntityDismountEvent
import org.bukkit.event.player.PlayerFishEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.entity.ProjectileHitEvent
import org.bukkit.event.entity.EntityShootBowEvent
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.block.BlockFadeEvent
import org.bukkit.event.block.BlockBurnEvent
import org.bukkit.event.block.BlockIgniteEvent
import org.bukkit.event.block.BlockGrowEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.BlockSpreadEvent
import org.bukkit.event.block.MoistureChangeEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerPortalEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.vehicle.VehicleEnterEvent
import org.bukkit.plugin.Plugin
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.particle.PaperViewerParticles
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.ActivityStatsIndex
import ru.ruscrafting.farms.domain.farmWeekStartEpochDay
import ru.ruscrafting.farms.domain.ArcFarmsState
import ru.ruscrafting.farms.domain.seederStage
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MineLocationKeys
import ru.ruscrafting.farms.domain.MineZoneLocations
import ru.ruscrafting.farms.domain.PlayerActivityStats
import ru.ruscrafting.farms.persistence.ArcFarmsStateRepository
import ru.ruscrafting.farms.persistence.FarmLocationRepository
import ru.ruscrafting.farms.persistence.FarmRouteRepository
import ru.ruscrafting.farms.persistence.FixedFarmCropJournal
import ru.ruscrafting.farms.persistence.MineBlockJournal
import ru.ruscrafting.farms.persistence.MineLocationRepository
import ru.ruscrafting.farms.network.ActivityNetworkGateway
import ru.ruscrafting.farms.network.NoOpActivityNetworkGateway
import ru.ruscrafting.farms.network.WorkdayState
import ru.ruscrafting.farms.paper.farm.FarmComponentGraph
import ru.ruscrafting.farms.paper.enterprise.WorksiteEnterpriseService
import ru.ruscrafting.farms.paper.enterprise.SupervisedEnterpriseMoneyTasks
import ru.ruscrafting.farms.paper.navigation.MineExpeditionNavigation
import ru.ruscrafting.farms.paper.navigation.MineExpeditionRoute
import ru.ruscrafting.farms.paper.navigation.ActivityTravelService
import ru.ruscrafting.farms.paper.lumber.LumbermillVersionedModule
import ru.ruscrafting.farms.paper.mine.MineVersionedModule
import ru.ruscrafting.farms.paper.mine.admin.MinePointAdminService
import ru.ruscrafting.farms.paper.mine.point.MinePointService
import ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess
import ru.ruscrafting.farms.paper.worksite.WorksiteEventRouter
import ru.ruscrafting.farms.paper.worksite.WorksiteParticipantSafety
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItemController
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentPlacementReport
import ru.ruscrafting.farms.paper.worksite.WorksiteRewardGrantService
import ru.ruscrafting.farms.paper.worksite.WorksiteAdminRegistry
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.random.RandomGenerator
import java.util.logging.Level
import ru.arc.paper.api.ArcSidebarHandle
import ru.arc.core.LifecycleTaskScope

class ArcFarmsService(
    private val plugin: Plugin,
    initialSettings: ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val stateRepository: ArcFarmsStateRepository,
    private val mineJournal: MineBlockJournal,
    private val fixedCropJournal: FixedFarmCropJournal,
    private val farmLocationRepository: FarmLocationRepository,
    private val farmRouteRepository: FarmRouteRepository,
    private val mineLocationRepository: MineLocationRepository,
    private val network: ActivityNetworkGateway = NoOpActivityNetworkGateway,
    private val transfer: BackendTransfer = BackendTransfer { _, _ -> false },
    private val debug: ArcFarmsDebug = ArcFarmsDebug({ false }) {},
    private val regionGateway: RegionGateway = CuboidRegionGateway(),
    private val economy: FarmEconomyGateway = NoOpFarmEconomyGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: RandomGenerator = RandomGenerator.getDefault(),
    private val menus: ArcFarmsMenuPlatform,
    private val mineLift: MineLiftAccess? = null,
    private val sidebar: ArcSidebarHandle? = null,
    private val calculate: (() -> Unit) -> CompletableFuture<Unit> = { action ->
        action(); CompletableFuture.completedFuture(Unit)
    },
    private val retainStorage: (() -> CompletableFuture<Unit>) -> Unit = {},
    private val displays: PaperPacketDisplays,
    private val viewerParticles: PaperViewerParticles,
) : AutoCloseable {
    @Volatile
    private var settings: ArcFarmsConfig = initialSettings
    private val stats = ActivityStatsIndex(currentWeekStartEpochDay = { farmWeekStartEpochDay(clock()) }, calculate = calculate)
    internal fun captureNative(isCurrent: () -> Boolean, step: () -> Boolean): CompletableFuture<Unit> =
        lifecycleTaskSupervisor.capture(lifecycleTaskSupervisor.token(), { !closed && isCurrent() }, step)

    fun reportCommandFailure(sender: org.bukkit.command.CommandSender, label: String, failure: Exception) {
        plugin.logger.log(Level.SEVERE, "ArcFarms command failed: /$label", failure)
        sender.sendMessage(locale.render(MessageKey.GENERIC_ERROR, sender))
    }
    private val interactionCooldowns = mutableMapOf<String, Long>()
    /** Journal/database callbacks are invalidated at every reload boundary. */
    private val lifecycleTaskSupervisor = RuntimeTaskSupervisor()
    /** In-progress gameplay delays keep running because runtime aggregates retain their identity. */
    private val gameplayTaskSupervisor = RuntimeTaskSupervisor()
    /** Periodic loops are restarted so interval settings take effect immediately. */
    private val periodicTaskSupervisor = RuntimeTaskSupervisor()
    private val worksiteAdapter = PaperWorksiteAdapter(
        plugin = plugin,
        locale = locale,
        settings = { settings },
        debug = debug,
        network = network,
        stats = stats,
        lifecycleSupervisor = lifecycleTaskSupervisor,
        calculate = calculate,
        retainStorage = retainStorage,
        delayedSupervisor = gameplayTaskSupervisor,
        operational = ::isOperational,
        access = ::hasAccess,
        interaction = ::allowInteraction,
        interactionReset = interactionCooldowns::remove,
        interactionResetMatching = { fragment -> interactionCooldowns.keys.removeIf { fragment in it } },
        adminEditing = ::isAdminEditing,
        persist = ::persistAsync,
        guard = ::runGuarded,
        sidebar = sidebar,
    )
    private val worksitePorts = worksiteAdapter.ports()
    private val worksiteServiceItems = ru.ruscrafting.farms.paper.worksite.LateBoundWorksiteServiceItems()
    private val runtimeValidator = ArcFarmsRuntimeValidator(regionGateway, { economy.available }, fixedCropJournal, mineJournal)
    private val enterprise = WorksiteEnterpriseService(
        { settings }, debug, clock, economy, ::persistAsync, SupervisedEnterpriseMoneyTasks(lifecycleTaskSupervisor),
    )
    private val farm = FarmComponentGraph(
        plugin = plugin,
        settings = { settings },
        locale = locale,
        fixedCropJournal = fixedCropJournal,
        farmLocationRepository = farmLocationRepository,
        farmRouteRepository = farmRouteRepository,
        debug = debug,
        economy = economy,
        runtimeValidator = runtimeValidator,
        regionGateway = regionGateway,
        ports = worksitePorts,
        serviceItems = worksiteServiceItems,
        taskSupervisor = lifecycleTaskSupervisor,
        clock = clock,
        random = random,
        weeklyContribution = { playerId -> stats.weeklyContribution(playerId, ActivityKind.FARM) },
        currentWeekStart = { farmWeekStartEpochDay(clock()) },
        persistAsync = ::persistAsync,
        enterprise = enterprise.farm,
        menus = menus,
        displays = displays,
        viewerParticles = viewerParticles,
    )
    private val worksiteRewards = WorksiteRewardGrantService(farm.rewards)
    private val lumbermillModule = LumbermillVersionedModule(plugin, initialSettings.serverId, displays,
        initialSettings.lumbermill, locale, worksitePorts.access, worksitePorts.audience, worksitePorts.state,
        worksitePorts.tasks, worksiteServiceItems, clock, worksitePorts.network)
    private val minePointService = MinePointService(mineLocationRepository)
    private val mineModule = MineVersionedModule(
        plugin, initialSettings.serverId, initialSettings.mines, regionGateway, locale, mineJournal, worksitePorts,
        debug, clock, random, worksiteServiceItems, rewardGrants = worksiteRewards, lift = mineLift, points = minePointService,
    )
    private val minePointAdmin = MinePointAdminService(
        locale = locale,
        port = worksitePorts.audience,
        state = worksitePorts.state,
        debug = debug,
        pointService = minePointService,
        zone = { zoneId -> settings.mines.firstOrNull { it.id.equals(zoneId, ignoreCase = true) } },
        region = { zone -> regionGateway.resolve(zone.reference) },
    )
    internal val worksiteAdmins = WorksiteAdminRegistry(listOf(lumbermillModule, mineModule))
    private val worksites = WorksiteModuleRegistry(listOf(farm.module, lumbermillModule, mineModule))
    private val serviceItems = WorksiteServiceItemController(plugin, worksites).also(worksiteServiceItems::bind)
    private val participantSafety = WorksiteParticipantSafety(serviceItems, listOf(worksites))
    private val worksiteEvents = WorksiteEventRouter(worksites, serviceItems, participantSafety)
    private val travelService = ActivityTravelService(
        settings = { settings },
        debug = debug,
        access = worksitePorts.access,
        audience = worksitePorts.audience,
        tasks = worksitePorts.tasks,
        network = network,
        transfer = transfer,
        points = farm.pointService,
        farms = farm.runtimes,
        auxiliary = worksites,
    )
    private val expeditionNavigation = MineExpeditionNavigation(
        mineModule.expeditionGates, travelService, worksitePorts.access, worksitePorts.tasks, locale,
    )
    @Volatile private var started = false
    @Volatile private var closed = false
    private var stateSafeToPersist = false
    private var persistenceSuspended = false
    private var persistenceRequestedWhileSuspended = false
    private var seederVisualTick = 0L
    private val reloadTasks = LifecycleTaskScope()
    private var reloadPending = false
    fun start() {
        check(!started && !closed) { "ArcFarms service cannot be started in its current lifecycle state" }
        lifecycleTaskSupervisor.activate()
        gameplayTaskSupervisor.activate()
        try {
            startActivatedRuntime()
        } catch (failure: Throwable) {
            runCatching(lifecycleTaskSupervisor::cancelAll).exceptionOrNull()?.let(failure::addSuppressed)
            runCatching(gameplayTaskSupervisor::cancelAll).exceptionOrNull()?.let(failure::addSuppressed)
            runCatching(periodicTaskSupervisor::cancelAll).exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
    private fun startActivatedRuntime() {
        runtimeValidator.validateRuntime(settings)
        runtimeValidator.validateLocations(settings, farm.pointService.load())
        minePointService.load()
        minePointAdmin.validate(settings.mines)
        val loaded = stateRepository.load()
        val persisted = runtimeValidator.reconcileOrderProgress(settings, loaded)
        runtimeValidator.validatePersisted(settings, persisted)
        MineController.validateJournalMaterials(mineJournal)
        stats.replace(persisted.stats)
        farm.rewards.replace(persisted.pendingFarmRewards, persisted.claimedFarmRewardSequences,
            persisted.farmRewardMoneyDeliveries.orEmpty())
        farm.perks.replace(persisted.farmPerks.orEmpty())
        val recoveredEnterpriseMoney = enterprise.replace(persisted.worksiteEnterprise)
        farm.orderCycle.replace(persisted.pausedFarmZones.orEmpty())
        rebuild(persisted)
        val enterpriseChanged = recoveredEnterpriseMoney || enterprise.reconcileFarms(farm.runtimes.snapshot())
        worksites.cleanup("service_start")
        worksites.activateLoadedState()
        startTasks()
        stateSafeToPersist = true
        started = true
        if (persisted != loaded || enterpriseChanged) persistAsync()
        lifecycleTaskSupervisor.runLater(1L) {
            if (isOperational()) farm.rewards.deliverPending(Bukkit.getOnlinePlayers())
        }
        plugin.logger.info(
            "ArcFarms ready: ${farm.runtimes.size} farm, ${lumbermillModule.zoneCount} lumbermill, ${mineModule.zoneCount} mine zones; " +
                "${mineModule.pendingBlockCount} pending mine blocks",
        )
    }
    fun reload(candidate: ArcFarmsConfig, publishSettings: (ArcFarmsConfig) -> Unit): CompletableFuture<Unit> {
        check(started && !closed && !reloadPending) { "ArcFarms service is not ready for reload" }
        ArcFarmsHotReloadPolicy.validate(settings, candidate)
        require(!farm.pointService.isSaving && !farm.routeAdmin.isSaving) { "ArcFarms cannot reload while admin points are being saved" }
        require(!farm.worldAdmin.backupBusy()) { "ArcFarms cannot reload while a farm backup operation is active" }
        runtimeValidator.validateRuntime(candidate)
        runtimeValidator.validateLocations(candidate, farm.pointService.snapshot())
        minePointAdmin.validate(candidate.mines)
        reloadPending = true
        val token = reloadTasks.token()

        fun commitCurrent(): CompletableFuture<Unit> {
            val validationSnapshot = runtimeValidator.reconcileOrderProgress(candidate, snapshotState())
            runtimeValidator.validateReload(candidate, validationSnapshot)
            farm.rewards.prepareForLifecycleBoundary()
            farm.perks.beforeReload()
            val snapshot = snapshotState()
            val reconciledSnapshot = runtimeValidator.reconcileOrderProgress(candidate, snapshot)
            return stateRepository.saveAsync(snapshot).thenCompose {
                reloadTasks.callSync(token) {
                    check(started && !closed) { "ArcFarms closed during reload" }
                    // Gameplay continues while disk is busy. Never publish a runtime from an older state.
                    if (snapshotState() != snapshot) return@callSync commitCurrent()
                    val previous = settings
                    persistenceSuspended = true
                    persistenceRequestedWhileSuspended = false
                    publishSettings(candidate)
                    try {
                        stopTasks()
                        lifecycleTaskSupervisor.restart()
                        val enterpriseChanged = reconfigureRuntime(candidate, reconciledSnapshot, "reload")
                        val acknowledged = if (enterpriseChanged || reconciledSnapshot != snapshot)
                            stateRepository.saveAsync(snapshotState()) else CompletableFuture.completedFuture(Unit)
                        persistenceSuspended = false
                        if (persistenceRequestedWhileSuspended) {
                            persistenceRequestedWhileSuspended = false
                            persistAsync()
                        }
                        acknowledged.handle { _, failure -> failure }.thenCompose { failure -> reloadTasks.callSync(token) {
                            if (failure != null) {
                                stateSafeToPersist = false
                                started = false
                                throw ArcFarmsAmbiguousLiveReloadException(failure)
                            }
                            plugin.logger.info("ArcFarms reloaded with ${farm.runtimes.size + lumbermillModule.zoneCount + mineModule.zoneCount} zones")
                        } }
                    } catch (failure: Exception) {
                        plugin.logger.log(Level.SEVERE, "ArcFarms reload failed after runtime mutation; restoring the previous runtime", failure)
                        publishSettings(previous)
                        val rollback = runCatching {
                            stopTasks()
                            lifecycleTaskSupervisor.restart()
                            reconfigureRuntime(previous, snapshot, "reload_rollback")
                        }
                        if (rollback.isFailure) {
                            stateSafeToPersist = false
                            started = false
                            failure.addSuppressed(requireNotNull(rollback.exceptionOrNull()))
                            plugin.logger.log(Level.SEVERE, "ArcFarms reload rollback failed; the plugin must be disabled", rollback.exceptionOrNull())
                        }
                        persistenceRequestedWhileSuspended = false
                        persistenceSuspended = false
                        CompletableFuture.failedFuture(failure)
                    }
                }.thenCompose { it }
            }
        }
        return runCatching(::commitCurrent).getOrElse { CompletableFuture.failedFuture(it) }
            .whenComplete { _, _ -> reloadTasks.runSync(token) { reloadPending = false } }
    }

    fun isOperational(): Boolean = started && !closed

    fun refreshPresentation() {
        if (!isOperational()) return
        updatePlayerGuidance()
        farm.module.updatePlayerTimes()
    }

    private fun reconfigureRuntime(candidate: ArcFarmsConfig, snapshot: ArcFarmsState, reason: String): Boolean {
        worksiteEvents.release(Bukkit.getOnlinePlayers(), WorksitePlayerReleaseReason.RELOAD)
        worksites.beforeReload(reason)
        settings = candidate
        var enterpriseChanged = enterprise.replace(snapshot.worksiteEnterprise)
        reconfigure(snapshot)
        enterpriseChanged = enterprise.reconcileFarms(farm.runtimes.snapshot()) || enterpriseChanged
        if (enterpriseChanged) persistenceRequestedWhileSuspended = true
        worksites.activateLoadedState()
        startTasks()
        refreshPresentation()
        lifecycleTaskSupervisor.runLater(1L) {
            if (isOperational()) farm.rewards.deliverPending(Bukkit.getOnlinePlayers())
        }
        return enterpriseChanged
    }

    fun onBreakLowest(event: BlockBreakEvent) {
        worksiteEvents.onBreakLowest(event)
        farm.events.onBreakLowest(event)
    }
    fun onBreakHigh(event: BlockBreakEvent) = worksiteEvents.onBreakHigh(event)
    fun onBlockDamage(event: org.bukkit.event.block.BlockDamageEvent) = worksiteEvents.onBlockDamage(event)
    fun onSwing(event: org.bukkit.event.player.PlayerAnimationEvent) = worksiteEvents.onSwing(event)
    fun onBucketFill(event: org.bukkit.event.player.PlayerBucketFillEvent) = worksiteEvents.onBucketFill(event)
    fun onBreakMonitor(event: BlockBreakEvent) = worksiteEvents.onBreakMonitor(event)
    fun onBlockDrop(event: BlockDropItemEvent) = farm.events.onBlockDrop(event)
    fun onInteractLowest(event: PlayerInteractEvent) = farm.events.onInteractLowest(event)
    fun onInteract(event: PlayerInteractEvent) = worksiteEvents.onInteract(event)
    fun onBlockFromTo(event: org.bukkit.event.block.BlockFromToEvent) = farm.events.onBlockFromTo(event)
    fun guardMovement(event: PlayerMoveEvent) = worksiteEvents.guardMovement(event)
    fun onMove(event: PlayerMoveEvent): Boolean {
        if (event.hasChangedBlock()) return worksiteEvents.onMove(event)
        return event.hasChangedPosition() && farm.events.onPortalStep(event)
    }
    fun onTeleport(event: PlayerTeleportEvent) = worksiteEvents.onTeleport(event)
    fun onPortal(event: PlayerPortalEvent) {
        worksiteEvents.onMove(event)
        worksiteEvents.release(event.player, WorksitePlayerReleaseReason.PORTAL_OUT)
    }
    fun onQuit(player: Player) {
        worksiteEvents.release(player, WorksitePlayerReleaseReason.QUIT)
    }
    fun onInteractEntityLowest(event: PlayerInteractEntityEvent) = farm.events.onInteractEntityLowest(event)
    fun onInteractEntity(event: PlayerInteractEntityEvent) = worksiteEvents.onInteractEntity(event) { farm.events.onInteractEntity(event) }
    fun onAttackEntity(event: PrePlayerAttackEntityEvent) = farm.events.onSeederAttack(event) || worksiteEvents.onAttackEntity(event)
    internal fun farmListeners() = listOf(farm.boundaries, farm.playerProtection, farm.workerProtection)
    fun onVehicleEnter(event: VehicleEnterEvent) = farm.events.onVehicleEnter(event)
    fun onDismount(event: EntityDismountEvent) = farm.events.onDismount(event)
    fun onEntityDamage(event: EntityDamageEvent) = worksiteEvents.onEntityDamage(event) { farm.events.onEntityDamage(event) }
    fun onEntityTarget(event: EntityTargetLivingEntityEvent) = farm.events.onEntityTarget(event)
    fun onFish(event: PlayerFishEvent) = farm.events.onFish(event)
    fun onProjectileHitLowest(event: ProjectileHitEvent) = farm.events.onProjectileHitLowest(event)
    fun onProjectileHit(event: ProjectileHitEvent) = farm.events.onProjectileHit(event)
    fun onLoadCrossbow(event: EntityLoadCrossbowEvent) = farm.events.onLoadCrossbow(event)
    fun onShootBow(event: EntityShootBowEvent) = farm.events.onShootBow(event)
    fun onMoistureChange(event: MoistureChangeEvent) = farm.events.onMoistureChange(event)
    fun toggleAdminEdit(player: Player): Boolean? = farm.worldAdmin.toggleEdit(player)
    fun toggleAdminInspect(player: Player): Boolean = farm.worldAdmin.toggleInspect(player)
    fun adminStartFarmBlockReset(player: Player, zoneId: String): Boolean =
        farm.worldAdmin.startBlockReset(player, zoneId)
    fun adminStartFarmRoute(player: Player, zoneId: String, routeName: String = "main"): Boolean =
        farm.routeAdmin.start(player, zoneId, routeName)
    fun adminFinishFarmRoute(player: Player): Boolean = farm.routeAdmin.finish(player)
    fun adminCancelFarmRoute(player: Player): Boolean = farm.routeAdmin.cancel(player)

    fun adminClearFarmRoute(player: Player, zoneId: String, routeName: String = "main"): Boolean =
        farm.routeAdmin.clear(player, zoneId, routeName)

    fun adminFarmRouteStatus(player: Player, zoneId: String, routeName: String = "main"): Boolean =
        farm.routeAdmin.status(player, zoneId, routeName)

    fun adminFarmRouteNames(zoneId: String): List<String> = farm.routeAdmin.names(zoneId)

    fun adminFarmBlockResetStatus(player: Player, zoneId: String): Boolean =
        farm.worldAdmin.blockResetStatus(player, zoneId)

    fun adminSaveFarmBackup(player: Player, zoneId: String): Boolean =
        farm.worldAdmin.saveBackup(player, zoneId)

    fun adminRestoreFarmBackup(player: Player, zoneId: String, backupId: String): Boolean =
        farm.worldAdmin.restoreBackup(player, zoneId, backupId)

    fun adminListFarmBackups(player: Player, zoneId: String): Boolean =
        farm.worldAdmin.listBackups(player, zoneId)

    fun adminFarmBackupStatus(player: Player, zoneId: String): Boolean =
        farm.worldAdmin.backupStatus(player, zoneId)

    fun adminUnmanageSelection(player: Player, zoneId: String): Boolean =
        farm.worldAdmin.unmanageSelection(player, zoneId)

    /** Snapshot on the command thread. Reading it never reconciles entities or requests chunks. */
    fun debugSnapshot(zone: String?): List<String> = buildList {
        val storage = stateRepository.health()
        val zones = farm.runtimes
        add("ArcFarms build=${plugin.pluginMeta.version} ready=${started && !closed && !reloadPending} " +
            "storage_pending=${storage.pendingRequests} storage_failures=${storage.failedRequests} " +
            "workday=${workday()?.cycle ?: "unavailable"} farms=${zones.size} editing=${farm.worldAdmin.hasEditingSessions}")
        val selected = if (zone == null) zones.snapshot().take(3) else listOfNotNull(zones.byId(zone))
        if (zone != null && selected.isEmpty()) add("farm=unknown")
        if (zone == null && zones.size > selected.size) add("farms_omitted=${zones.size - selected.size}")
        for (runtime in selected) {
            val state = runtime.state
            add("farm=${runtime.settings.id} world=${runtime.region.world.name} protect_world=${runtime.settings.protectWorld} " +
                "shift=${state.sequence} phase=${state.phase} incident=${state.incidentType ?: "none"} " +
                "stage=${state.seederStage() ?: "none"} tilled=${state.preparationProgress}/${state.preparationRequired} " +
                "planted=${state.plantingProgress}/${state.preparationRequired}")
            if (state.seederStage() != null) add(farm.seederDiagnostics(runtime))
            if (runtime.settings.harvestWorkers) add("harvest_workers=" + farm.workerDiagnostics(runtime))
            if (state.incidentType == ru.ruscrafting.farms.domain.FarmIncidentType.BOAR_BREAKOUT) add(farm.boarDiagnostics(runtime))
        }
    }

    fun farmZoneIds(): List<String> = farm.runtimes.snapshot().map { it.settings.id }

    /** The command surface uses the typed worksite registry instead of mine internals. */
    internal fun editExpeditionFurnishings(player: Player, action: String?) = mineModule.editExpeditionFurnishings(player,action)
    internal fun expeditionStock() = mineModule.expeditionStock()
    internal fun rebuildExpeditionStock(kind: ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind?) = mineModule.rebuildExpeditionStock(kind)
    fun factoryExperiments(zoneId: String, preset: String): Boolean {
        val zone = mineZoneIds().firstOrNull { it.equals(zoneId, ignoreCase = true) } ?: return false
        return mineModule.configureFactoryExperiments(zone, preset)
    }

    fun mineZoneIds(): List<String> = worksiteAdmins.zoneIds(ActivityKind.MINE)

    fun mineIncidentIds(): List<String> =
        worksiteAdmins.handler(ActivityKind.MINE)?.incidentIds().orEmpty()

    fun minePointKinds(): List<String> = MineLocationKeys.all

    fun adminMinePoints(zoneId: String): MineZoneLocations? = minePointAdmin.points(zoneId)

    fun adminSetMinePoint(player: Player, zoneId: String, kind: String): Boolean =
        minePointAdmin.set(player, zoneId, kind)

    fun adminClearMinePoint(player: Player, zoneId: String, kind: String): Boolean =
        minePointAdmin.clear(player, zoneId, kind)

    fun adminSetMineIncident(player: Player, zoneId: String, incidentId: String): Boolean =
        worksiteAdmins.handler(ActivityKind.MINE)?.forceIncident(zoneId, incidentId, clock()) == true

    fun adminSetMineIncidentAsync(player: Player, zoneId: String, incidentId: String): java.util.concurrent.CompletableFuture<Boolean> =
        worksiteAdmins.handler(ActivityKind.MINE)?.forceIncidentAsync(zoneId, incidentId, clock())
            ?: java.util.concurrent.CompletableFuture.completedFuture(false)

    internal fun mineIncidentDiagnostics(zoneId: String): List<MineIncidentPlacementReport> =
        mineModule.incidentDiagnostics(zoneId)

    internal fun mineIncidentDiagnostics(zoneId: String, type: MineIncidentType): MineIncidentPlacementReport? =
        mineModule.incidentDiagnostics(zoneId, type)

    fun farmOrderIds(zoneId: String): List<String> = farm.runtimes.byId(zoneId)
        ?.orderList
        ?.map(FarmOrder::id)
        .orEmpty()

    fun adminFarmPoints(zoneId: String): Map<FarmPointKind, FarmPointPosition>? = farm.pointAdmin.points(zoneId)

    fun adminOverriddenFarmPoints(zoneId: String): Set<FarmPointKind>? = farm.pointAdmin.overridden(zoneId)

    fun adminSetFarmPoint(player: Player, zoneId: String, kind: FarmPointKind): Boolean =
        farm.pointAdmin.set(player, zoneId, kind)

    fun adminClearFarmPoint(player: Player, zoneId: String, kind: FarmPointKind): Boolean =
        farm.pointAdmin.clear(player, zoneId, kind)

    fun adminSetFarmStageAsync(player: Player, zoneId: String, stage: String): CompletableFuture<Boolean> =
        farm.gameplayAdmin.setStageAsync(player, zoneId, stage)

    fun adminAdvanceFarmAsync(player: Player, zoneId: String): CompletableFuture<Boolean> =
        farm.gameplayAdmin.advanceAsync(player, zoneId)

    fun adminSetFarmStage(player: Player, zoneId: String, stage: String): Boolean =
        farm.gameplayAdmin.setStage(player, zoneId, stage)

    fun adminStopFarmOrderCycle(player: Player, zoneId: String): Boolean =
        farm.gameplayAdmin.stopCycle(player, zoneId)

    fun adminStartFarmOrderCycle(player: Player, zoneId: String): Boolean =
        farm.gameplayAdmin.startCycle(player, zoneId)

    fun adminAdvanceFarm(player: Player, zoneId: String): Boolean =
        farm.gameplayAdmin.advance(player, zoneId)

    fun adminDebugFarmStatus(player: Player, zoneId: String): Boolean =
        farm.gameplayAdmin.status(player, zoneId)

    fun adminSetFarmContract(player: Player, zoneId: String, orderId: String): Boolean =
        farm.gameplayAdmin.setContract(player, zoneId, orderId)

    fun adminGiveFarmSupply(player: Player, zoneId: String, rawKind: String): Boolean =
        farm.gameplayAdmin.giveSupply(player, zoneId, rawKind)

    fun adminShowFarmGuidance(player: Player, zoneId: String): Boolean =
        farm.gameplayAdmin.showGuidance(player, zoneId)

    fun onDrop(event: PlayerDropItemEvent) {
        worksiteEvents.onDrop(event)
        farm.events.onDrop(event)
    }
    fun onDeath(event: PlayerDeathEvent) {
        farm.events.onDeath(event)
        worksiteEvents.onDeath(event.entity, event.drops)
    }
    fun onInventoryClick(event: InventoryClickEvent) {
        worksiteEvents.onInventoryClick(event)
        farm.events.onInventoryClick(event)
    }
    fun onInventoryDrag(event: InventoryDragEvent) {
        worksiteEvents.onInventoryDrag(event)
        farm.events.onInventoryDrag(event)
    }
    fun onEntityDeath(event: EntityDeathEvent) = worksiteEvents.onEntityDeath(event) { farm.events.onEntityDeath(event) }
    fun onEntityChangeBlock(event: EntityChangeBlockEvent) = farm.events.onEntityChangeBlock(event)
    fun onBlockFade(event: BlockFadeEvent) = farm.events.onBlockFade(event)
    fun onBlockBurn(event: BlockBurnEvent) = farm.events.onBlockBurn(event)
    fun onBlockIgnite(event: BlockIgniteEvent) = farm.events.onBlockIgnite(event)
    fun onBlockSpread(event: BlockSpreadEvent) = farm.events.onBlockSpread(event)
    fun onBlockGrow(event: BlockGrowEvent) = farm.events.onBlockGrow(event)
    fun onBlockPlace(event: BlockPlaceEvent) {
        if (protectsTemporaryBlock(event.blockPlaced.location, event.player)) event.isCancelled = true
        else if (!worksiteEvents.onBlockPlace(event)) farm.events.onBlockPlace(event)
    }
    fun allowsTemporaryFlow(from: Location, to: Location) = mineModule.allowsTemporaryFlow(from, to)

    fun protectsTemporaryBlock(location: org.bukkit.Location, player: Player? = null): Boolean =
        (player == null || !isAdminEditing(player)) && worksiteEvents.protectsTemporaryBlock(location)
    fun statuses(): List<ActivityStatus> = worksites.statuses()
    fun sawmillSnapshot(): Map<String, Any> = lumbermillModule.sawmillSnapshot()
    fun enterpriseCompany(kind: ActivityKind) = enterprise.companyView(kind)
    fun enterpriseOwnership(kind: ActivityKind, playerId: UUID) = enterprise.ownershipView(kind, playerId)
    fun enterprisePlayerView(playerId: UUID) = enterprise.playerView(playerId)
    fun enterpriseParticipation(playerId: UUID) = enterprise.participationView(playerId)
    internal fun voteEnterprise(playerId: UUID, plan: ru.ruscrafting.farms.domain.enterprise.WorksiteEnterprisePlan, week: Long, complete: (Boolean) -> Unit) = enterprise.vote(playerId, plan, week, complete)
    internal fun buyFarmShares(player: org.bukkit.OfflinePlayer, shares: Int, complete: (ru.ruscrafting.farms.paper.enterprise.EnterpriseInvestmentActionResult) -> Unit) = enterprise.buyShares(player, shares, complete)
    internal fun withdrawFarmInvestment(player: org.bukkit.OfflinePlayer, complete: (ru.ruscrafting.farms.paper.enterprise.EnterpriseInvestmentActionResult) -> Unit) = enterprise.withdrawAccount(player, complete)
    fun playerStats(playerId: UUID): PlayerActivityStats = stats.player(playerId)
    fun leaderboard(kind: ActivityKind, limit: Int = 10): List<Pair<UUID, Long>> = stats.leaderboard(kind, limit)
    fun leaderboardRank(playerId: UUID): Int? = stats.farmRank(playerId)
    fun weeklyLeaderboard(kind: ActivityKind, limit: Int = 10): List<Pair<UUID, Long>> =
        stats.weeklyLeaderboard(kind, limit)
    fun weeklyLeaderboardRank(playerId: UUID): Int? = stats.farmWeeklyRank(playerId)
    fun weeklyContribution(playerId: UUID, kind: ActivityKind): Long = stats.weeklyContribution(playerId, kind)
    fun farmScoreboardActive(playerId: UUID): Boolean = farm.hud.active(playerId)
    fun farmScoreboardTitle(playerId: UUID): String = farm.hud.title(playerId)
    fun farmScoreboardLine(playerId: UUID, line: Int): String = farm.hud.line(playerId, line)
    fun onChunkLoad(chunk: org.bukkit.Chunk) = worksites.reconcileChunk(chunk)
    fun onEntitiesLoad(chunk: org.bukkit.Chunk, entities: List<org.bukkit.entity.Entity>) = mineModule.onEntitiesLoad(chunk, entities)
    fun onChunkUnload(chunk: org.bukkit.Chunk) = worksites.beforeChunkUnload(chunk)
    internal fun mineExpedition(player: Player) = expeditionNavigation.route(player)
    internal fun travelToExpedition(player: Player, route: MineExpeditionRoute? = null) = expeditionNavigation.go(player, route)
    fun canNavigate(kind: ActivityKind): Boolean = travelService.canNavigate(kind)
    fun travel(player: Player, kind: ActivityKind) = travelService.travel(player, kind)

    fun onJoin(player: Player) {
        farm.moles.recoverPlayer(player)
        worksiteEvents.onJoin(player)
        farm.supplies.removeServiceItems(player, reason = "player_join")
        lifecycleTaskSupervisor.runLater(1L) {
            if (isOperational() && player.isOnline) {
                farm.rewards.deliverPending(player)
                farm.hud.syncMusic(player, farm.module.hudRuntime(player), clock())
            }
        }
        travelService.claimJoin(player)
    }
    fun workday(): WorkdayState? = network.workday()
    fun isAvailable(kind: ActivityKind): Boolean = travelService.isAvailable(kind)
    fun canAccess(player: Player, kind: ActivityKind): Boolean = travelService.canAccess(player, kind)
    internal fun deferInventoryTransition(player: Player, expectedTop: org.bukkit.inventory.Inventory, transition: () -> Unit): Boolean = worksitePorts.tasks.deferInventoryTransition(player, expectedTop, transition)

    private fun rebuild(persisted: ArcFarmsState) {
        farm.module.rebuild(persisted)
        val cooldownMillis = settings.completedCooldownSeconds * 1_000L
        mineModule.rebuild(settings.mines, persisted.mines, cooldownMillis)
        lumbermillModule.rebuild(settings.lumbermill, persisted.lumbermills.orEmpty())
    }

    private fun reconfigure(persisted: ArcFarmsState) {
        farm.module.reconfigure(persisted)
        val cooldownMillis = settings.completedCooldownSeconds * 1_000L
        mineModule.reconfigure(settings.mines, persisted.mines, cooldownMillis)
        lumbermillModule.reconfigure(settings.lumbermill, persisted.lumbermills.orEmpty())
    }

    private fun startTasks() {
        periodicTaskSupervisor.activate()
        periodicTaskSupervisor.runTimer(1L, 1L) { runGuarded("farm_block_restores", farm.module::processRestores) }
        periodicTaskSupervisor.runTimer(1L, 1L) {
            val tick = ++seederVisualTick
            farm.module.updateSeeder(tick)
        }
        periodicTaskSupervisor.runTimer(20L, 20L) { runGuarded("tick", ::tick) }
        periodicTaskSupervisor.runTimer(10L, 10L) { worksites.emitGuidance(worksitePorts.tasks) }
        periodicTaskSupervisor.runTimer(5L, 5L) { farm.module.updateAmbient() }
        periodicTaskSupervisor.runTimer(1L, 1L) { farm.module.updateRaidMotion() }
        periodicTaskSupervisor.runTimer(1L, 1L) { farm.module.updatePlayerTimes() }
        periodicTaskSupervisor.runTimer(1L, 1L) { worksites.updateEveryTick(worksitePorts.tasks) }
        periodicTaskSupervisor.runTimer(
            settings.saveSeconds * 20L,
            settings.saveSeconds * 20L,
        ) { runGuarded("periodic_save") { persistAsync() } }
    }

    private fun stopTasks() = periodicTaskSupervisor.cancelAll()

    private fun tick() {
        val now = clock()
        runGuarded("enterprise_tick") { if (enterprise.tick()) persistAsync() }
        runGuarded("farm_music") {
            Bukkit.getOnlinePlayers().forEach { player -> farm.hud.syncMusic(player, farm.module.hudRuntime(player), now) }
        }
        worksites.tick(now, worksitePorts.tasks)
        runGuarded("player_guidance") { updatePlayerGuidance(worksitePorts.tasks) }
    }

    private inline fun runGuarded(scope: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            if (allowInteraction("runtime-error:$scope", TimeUnit.MINUTES.toMillis(1))) {
                plugin.logger.log(Level.SEVERE, "ArcFarms runtime task failed in $scope; other zones remain active", failure)
            }
        }
    }

    private fun updatePlayerGuidance(tasks: WorksiteTaskPort? = null) {
        val expectedBars = worksites.updateGuidance(tasks) ?: return
        worksitePorts.audience.reconcileBars(expectedBars)
    }

    private fun farmAt(location: Location): FarmRuntime? = farm.runtimes.at(location)

    private fun hasAccess(player: Player, permission: String): Boolean =
        player.hasPermission(permission) || player.hasPermission("arcfarms.admin")

    private fun isAdminEditing(player: Player): Boolean = farm.worldAdmin.isEditing(player)

    private fun allowInteraction(key: String, cooldownMillis: Long): Boolean {
        val now = clock()
        val previous = interactionCooldowns[key] ?: 0
        if (now >= previous && now - previous < cooldownMillis) return false
        interactionCooldowns[key] = now
        if (interactionCooldowns.size > MAX_INTERACTION_COOLDOWNS) {
            interactionCooldowns.entries.removeIf { timestamp ->
                now >= timestamp.value && now - timestamp.value > TimeUnit.HOURS.toMillis(1)
            }
            val iterator = interactionCooldowns.entries.iterator()
            while (interactionCooldowns.size > MAX_INTERACTION_COOLDOWNS && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        return true
    }

    private fun snapshotState(): ArcFarmsState {
        val rewards = farm.rewards.snapshot()
        return ArcFarmsState(
            farms = farm.runtimes.snapshot().associate { it.settings.id to it.state },
            pausedFarmZones = farm.orderCycle.snapshot(),
            mines = mineModule.states(),
            lumbermills = lumbermillModule.states(),
            stats = stats.snapshot(),
            pendingFarmRewards = rewards.pending,
            claimedFarmRewardSequences = rewards.claimed,
            farmRewardMoneyDeliveries = rewards.moneyDeliveries,
            farmPerks = farm.perks.snapshot(),
            worksiteEnterprise = enterprise.snapshot(),
        )
    }

    private fun persistAsync(): CompletableFuture<Unit> {
        if (persistenceSuspended) {
            persistenceRequestedWhileSuspended = true
            return CompletableFuture.failedFuture(IllegalStateException("ArcFarms persistence is suspended during reload"))
        }
        val startedAt = System.nanoTime()
        return runCatching {
            val snapshot = snapshotState()
            val onboardingReceipts = Bukkit.getOnlinePlayers().mapNotNull { player ->
                snapshot.stats[player.uniqueId]?.farmIntroductionEventId?.let { player.uniqueId to it }
            }.toMap()
            // Cleanup may still persist after gameplay has stopped; only optional replay needs an active token.
            val onboardingToken = runCatching { lifecycleTaskSupervisor.token() }.getOrNull()
            stateRepository.saveAsync(snapshot).also { operation ->
                operation.whenComplete { _, failure ->
                    if (failure == null && onboardingToken != null && onboardingReceipts.isNotEmpty())
                        lifecycleTaskSupervisor.runSync(onboardingToken) {
                            ru.ruscrafting.farms.paper.farm.shift.replayFarmOnboardingCompletions(onboardingReceipts, worksitePorts.tasks)
                        }
                }
            }
        }
            .onSuccess { operation ->
                operation.whenComplete { _, failure ->
                    if (failure != null) plugin.logger.log(Level.SEVERE, "Could not persist ArcFarms state", failure)
                    val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                    if (failure != null || elapsedMillis >= SLOW_PERSISTENCE_MILLIS) {
                        val health = stateRepository.health()
                        debug.event(
                            "state_persist",
                            "outcome" to if (failure == null) "slow" else "failed",
                            "elapsed_ms" to elapsedMillis,
                            "pending" to health.pendingRequests,
                            "max_ms" to health.maxDurationMillis,
                            "failures" to health.failedRequests,
                        )
                    }
                }
            }
            .getOrElse { failure ->
                plugin.logger.log(Level.SEVERE, "Could not schedule ArcFarms state persistence", failure)
                CompletableFuture.failedFuture(failure)
            }
    }

    override fun close() {
        if (closed) return
        closed = true
        started = false
        reloadTasks.close()
        val failures = mutableListOf<Throwable>()
        runCatching(farm.rewards::prepareForLifecycleBoundary).exceptionOrNull()?.let(failures::add)
        runCatching(::stopTasks).exceptionOrNull()?.let(failures::add)
        runCatching(lifecycleTaskSupervisor::cancelAll).exceptionOrNull()?.let(failures::add)
        runCatching(gameplayTaskSupervisor::cancelAll).exceptionOrNull()?.let(failures::add)
        runCatching { worksiteEvents.release(Bukkit.getOnlinePlayers(), WorksitePlayerReleaseReason.SHUTDOWN) }
            .exceptionOrNull()?.let(failures::add)
        runCatching { farm.hud.stopAllMusic("plugin_close") }.exceptionOrNull()?.let(failures::add)
        runCatching { farm.drought.clear("plugin_close") }.exceptionOrNull()?.let(failures::add)
        runCatching(farm.hud::hideBars).exceptionOrNull()?.let(failures::add)
        runCatching { farm.hud.restoreAll("plugin_close") }.exceptionOrNull()?.let(failures::add)
        runCatching { worksites.cleanup("plugin_close") }.exceptionOrNull()?.let(failures::add)
        runCatching(farm.worldAdmin::close).exceptionOrNull()?.let(failures::add)
        runCatching(farm.blockRegistry::close).exceptionOrNull()?.let(failures::add)
        if (stateSafeToPersist) runCatching { stateRepository.saveAsync(snapshotState()).whenComplete { _, failure ->
            if (failure != null) plugin.logger.log(Level.SEVERE, "Final ArcFarms state remains uncommitted", failure)
        } }.exceptionOrNull()?.let(failures::add)
        if (failures.isNotEmpty()) {
            throw IllegalStateException("ArcFarms service shutdown completed with ${failures.size} failure(s)", failures.first()).also {
                failures.drop(1).forEach(it::addSuppressed)
            }
        }
    }

    companion object {
        private const val MAX_INTERACTION_COOLDOWNS = 10_000
        private const val SLOW_PERSISTENCE_MILLIS = 50L
    }
}
