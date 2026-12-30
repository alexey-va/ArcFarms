package ru.ruscrafting.farms.paper.farm

import ru.ruscrafting.farms.paper.farm.incident.greenhouse.FarmHellGreenhouseIncident

import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerMoveEvent
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.ArcFarmsState
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmDeliveryPosition
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftEngine
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.ActivityStatus
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.FarmRuntimeFactory
import ru.ruscrafting.farms.paper.RegionGateway
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.worksite.captureLoadedChunks
import ru.ruscrafting.farms.paper.WorksiteModule
import ru.ruscrafting.farms.paper.WorksiteArmSwingHandler
import ru.ruscrafting.farms.paper.WorksiteBlockBreakHandler
import ru.ruscrafting.farms.paper.WorksiteFastVisualHandler
import ru.ruscrafting.farms.paper.WorksitePlayerInteractHandler
import ru.ruscrafting.farms.paper.WorksiteMoveHandler
import ru.ruscrafting.farms.paper.WorksiteTeleportRetention
import ru.ruscrafting.farms.paper.WorksiteGuidanceHandler
import ru.ruscrafting.farms.paper.blockIndexDefinition
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.care.FarmCarePlanService
import ru.ruscrafting.farms.paper.farm.care.mole.FarmMoleBurrowController
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.field.FarmFieldController
import ru.ruscrafting.farms.paper.farm.incident.drought.FarmDroughtIncident
import ru.ruscrafting.farms.paper.farm.incident.bird.FarmBirdIncident
import ru.ruscrafting.farms.paper.farm.incident.pest.FarmPestIncident
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.incident.route.FarmFoodDeliveryIncident
import ru.ruscrafting.farms.paper.farm.incident.processing.FarmProcessingIncident
import ru.ruscrafting.farms.paper.farm.incident.fire.FarmBarnFireIncident
import ru.ruscrafting.farms.paper.farm.incident.tornado.FarmTornadoIncident
import ru.ruscrafting.farms.paper.farm.incident.frost.FarmFrostIncident
import ru.ruscrafting.farms.paper.farm.incident.action.FarmActionIncidentController
import ru.ruscrafting.farms.paper.farm.leaderboard.FarmBoards
import ru.ruscrafting.farms.paper.farm.placement.FarmPlacementService
import ru.ruscrafting.farms.paper.farm.point.FarmPointService
import ru.ruscrafting.farms.paper.farm.perk.FarmPerkController
import ru.ruscrafting.farms.paper.farm.presentation.FarmGuidanceController
import ru.ruscrafting.farms.paper.farm.presentation.FarmHudController
import ru.ruscrafting.farms.paper.farm.recovery.FarmFixedCropRecoveryController
import ru.ruscrafting.farms.paper.farm.recovery.FarmIncidentRecoveryController
import ru.ruscrafting.farms.paper.farm.scene.FarmContractSceneController
import ru.ruscrafting.farms.paper.farm.shift.FarmOrderCycleController
import ru.ruscrafting.farms.paper.farm.shift.FarmShiftStartService
import ru.ruscrafting.farms.paper.farm.supply.FarmSupplyController
import ru.ruscrafting.farms.paper.farm.supply.FarmSupplyKind
import ru.ruscrafting.farms.paper.worksite.WorksiteParticipantOwner
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItemOwner
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity

/** Coordinates farm-zone lifecycle while feature owners retain their own state. */
internal class FarmModule(
    private val settings: () -> ArcFarmsConfig,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val tasks: WorksiteTaskPort,
    private val registry: FarmRuntimeRegistry,
    private val regionGateway: RegionGateway,
    private val blockRegistry: FarmBlockRegistry,
    private val orderCycle: FarmOrderCycleController,
    private val worldAdmin: FarmWorldAdminService,
    private val shiftStart: FarmShiftStartService,
    private val transitions: FarmTransitionSink,
    private val field: FarmFieldController,
    private val fixedCrops: FarmFixedCropRecoveryController,
    private val incidentRecovery: FarmIncidentRecoveryController,
    private val carePlans: FarmCarePlanService,
    private val care: FarmCareController,
    private val moles: FarmMoleBurrowController,
    private val drought: FarmDroughtIncident,
    private val pests: FarmPestIncident,
    private val birds: FarmBirdIncident,
    private val foodDelivery: FarmFoodDeliveryIncident,
    private val actionIncidents: FarmActionIncidentController,
    private val perks: FarmPerkController,
    private val special: FarmSpecialIncidentController,
    private val processing: FarmProcessingIncident,
    private val barnFire: FarmBarnFireIncident,
    private val frost: FarmFrostIncident,
    private val tornado: FarmTornadoIncident,
    private val greenhouse: FarmHellGreenhouseIncident,
    private val delivery: FarmDeliveryController,
    private val scene: FarmContractSceneController,
    private val boards: FarmBoards,
    private val supplies: FarmSupplyController,
    private val points: FarmPointProvider,
    private val pointService: FarmPointService,
    private val placement: FarmPlacementService,
    private val hud: FarmHudController,
    private val guidance: FarmGuidanceController,
    private val events: FarmEventRouter,
) : WorksiteModule<FarmShiftState>, WorksiteBlockBreakHandler, WorksitePlayerInteractHandler, WorksiteMoveHandler,
    WorksiteArmSwingHandler, WorksiteGuidanceHandler, WorksiteFastVisualHandler, WorksiteParticipantOwner, WorksiteTeleportRetention, WorksiteServiceItemOwner {
    override val kind: ActivityKind = ActivityKind.FARM
    override val zoneCount: Int get() = registry.size

    fun rebuild(persisted: ArcFarmsState) {
        registry.replace(FarmRuntimeFactory.build(settings(), persisted.farms, regionGateway))
        orderCycle.retain(registry.snapshot().mapTo(mutableSetOf()) { it.settings.id })
    }

    fun reconfigure(persisted: ArcFarmsState) {
        registry.reconfigure(FarmRuntimeFactory.build(settings(), persisted.farms, regionGateway))
        orderCycle.retain(registry.snapshot().mapTo(mutableSetOf()) { it.settings.id })
        supplies.reconfigurePlayerItems(registry.snapshot())
    }

    override fun activateLoadedState() {
        greenhouse.reconcileLoaded(registry.snapshot())
        org.bukkit.Bukkit.getOnlinePlayers().forEach(greenhouse::recoverPlayer)
        moles.reconcileLoaded()
        org.bukkit.Bukkit.getOnlinePlayers().forEach(moles::recoverPlayer)
        field.reconcile(registry.snapshot())
        reconcileLoadedBlockIndexes()
        fixedCrops.reconcileLoaded()
        registry.snapshot().forEach(::ensureSupplies)
        registry.snapshot().forEach(scene::ensure)
        registry.snapshot().forEach(perks::ensure)
        registry.snapshot().forEach(special::ensure)
        registry.snapshot().forEach(actionIncidents::ensure)
        registry.snapshot().forEach(processing::ensure)
        registry.snapshot().forEach(barnFire::ensure)
        registry.snapshot().forEach(frost::ensure)
        boards.activate(registry.snapshot())
    }

    override fun beforeChunkUnload(chunk: Chunk) {
        scene.beforeChunkUnload(chunk)
        special.beforeChunkUnload(chunk)
        barnFire.beforeChunkUnload(chunk)
    }

    override fun reconcileChunk(chunk: Chunk) {
        greenhouse.onChunkLoad(chunk, registry.snapshot())
        moles.onChunkLoad(chunk)
        scene.onChunkLoad(chunk)
        special.onChunkLoad(chunk)
        processing.onChunkLoad(chunk)
        registry.snapshot().asSequence().filter { it.region.world == chunk.world }.forEach { runtime ->
            blockRegistry.reconcileChunk(runtime.blockIndexDefinition(), chunk)
        }
        fixedCrops.reconcileChunk(chunk)
        var removed = 0
        chunk.entities.filter { entity ->
            pests.ownsPest(entity) || pests.ownsNest(entity) || birds.owns(entity) || foodDelivery.owns(entity) ||
                actionIncidents.owns(entity) ||
                processing.owns(entity) || delivery.owns(entity) || supplies.owns(entity) ||
                care.owns(entity) || perks.owns(entity) || frost.owns(entity) || tornado.owns(entity) || greenhouse.owns(entity)
        }.forEach { entity ->
            entity.remove()
            removed++
        }
        if (removed > 0) debug.event(
            "farm_transient_entities_reconciled", "world" to chunk.world.name,
            "chunk" to "${chunk.x},${chunk.z}", "removed" to removed, "reason" to "chunk_load",
        )
    }

    override fun beforeReload(reason: String) {
        boards.close()
        fixedCrops.clearPreviews()
        special.clearFireflies()
        guidance.clearCompass()
        scene.clearAmbient()
        tornado.cleanup()
        greenhouse.cleanup()
        blockRegistry.beforeReload()
        shiftStart.clearPending()
        orderCycle.clearPending()
        field.beforeReload()
        perks.beforeReload()
        moles.beforeReload()
        pests.beforeReload()
        birds.beforeReload()
        actionIncidents.beforeReload()
    }

    fun processRestores() {
        val runtimes = registry.snapshot()
        val hasEditor = worldAdmin.anyEditing()
        if (!hasEditor) care.processIrrigation()
        val moleBlockBudget = runtimes.maxOfOrNull { it.settings.moleBurrow.blocksPerTick } ?: 8
        moles.processBlocks(moleBlockBudget)
        greenhouse.processBlocks(runtimes, moleBlockBudget)
        val limit = runtimes.maxOfOrNull { it.settings.restoreBlocksPerTick } ?: 1
        special.processRestores(limit).forEach { chunk ->
            runtimes.filter { it.region.world === chunk.world }.forEach { runtime ->
                blockRegistry.reconcileChunk(runtime.blockIndexDefinition(), chunk)
            }
        }
        fixedCrops.processDue(limit)
        runtimes.forEach { runtime ->
            if (shiftStart.isPending(runtime.settings.id)) return@forEach
            if (field.isPending(runtime)) return@forEach
            if (hasEditor && isAdminEditing(runtime)) return@forEach
            if (field.resumeSeederAfterRecovery(runtime)) return@forEach
            var remaining = runtime.settings.restoreBlocksPerTick
            val patchLimit = if (runtime.state.mechanizedPreparation) runtime.state.preparationPatch.size.coerceAtLeast(1) else remaining
            if (runtime.state.preparationPatch.isNotEmpty() && !runtime.state.preparationReleased) {
                val token = tasks.lifecycleToken()
                val sequence = runtime.state.sequence
                val patch = runtime.state.preparationPatch
                field.releaseAsync(runtime, patchLimit).whenComplete { release, failure -> tasks.runSync(token) {
                    if (runtime.state.sequence != sequence || runtime.state.preparationPatch !== patch) return@runSync
                    if (failure != null) {
                        if (access.allowInteraction("farm-release-failed:${runtime.settings.id}", 10_000))
                            state.log(java.util.logging.Level.WARNING, "Farm patch release will retry: ${runtime.settings.id}", failure)
                    } else if (release.complete) {
                        runtime.state = runtime.state.copy(preparationReleased = true)
                        state.persistAsync()
                    }
                } }
                return@forEach
            }
            if (remaining > 0 && field.hasPendingAutomaticQuota(runtime)) {
                val token = tasks.lifecycleToken()
                field.finishAutomaticQuotaAsync(runtime, patchLimit).whenComplete { _, failure -> tasks.runSync(token) {
                    if (failure != null && access.allowInteraction("farm-auto-finish:${runtime.settings.id}", 10_000))
                        state.log(java.util.logging.Level.WARNING, "Farm automatic quota will retry: ${runtime.settings.id}", failure)
                } }
                return@forEach
            }
            if (
                remaining > 0 && runtime.state.phase !in setOf(FarmPhase.INCIDENT, FarmPhase.CARE) &&
                incidentRecovery.pending(runtime)
            ) {
                remaining -= incidentRecovery.restore(runtime, remaining, drought.hasActiveWater(runtime.settings.id))
            }
            if (remaining > 0 && runtime.state.phase == FarmPhase.COOLDOWN &&
                !incidentRecovery.pending(runtime) && runtime.state.preparationPatch.isNotEmpty()
            ) {
                val token = tasks.lifecycleToken()
                val sequence = runtime.state.sequence
                val patch = runtime.state.preparationPatch
                field.restoreOriginalAsync(runtime, remaining).whenComplete { complete, failure -> tasks.runSync(token) {
                    if (runtime.state.sequence != sequence || runtime.state.preparationPatch !== patch) return@runSync
                    if (failure != null) {
                        if (access.allowInteraction("farm-restore-failed:${runtime.settings.id}", 10_000))
                            state.log(java.util.logging.Level.WARNING, "Farm patch restoration will retry: ${runtime.settings.id}", failure)
                    } else if (complete) field.clearState(runtime)
                } }
            }
        }
    }

    fun updateSeeder(tick: Long) = registry.snapshot().forEach { runtime ->
        tasks.guarded("farm_seeder:${runtime.settings.id}") {
            if (!isAdminEditing(runtime)) care.updateSeeder(runtime, processField = tick % 5L == 0L)
        }
    }

    fun updateAmbient() {
        worldAdmin.renderInspectViews()
        registry.snapshot().forEach { runtime ->
            tasks.guarded("farm_harvest_scene:${runtime.settings.id}") {
                scene.updateAmbient(runtime, isAdminEditing(runtime))
            }
            tasks.guarded("farm_animals:${runtime.settings.id}") {
                if (!isAdminEditing(runtime)) {
                    care.updateAnimals(runtime)
                    actionIncidents.update(runtime)
                    if (runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.NIGHT_SHIFT) {
                        special.updateLights(runtime)
                    }
                }
            }
        }
    }

    fun updateRaidMotion() = registry.snapshot().forEach { runtime ->
        tasks.guarded("farm_raid_motion:${runtime.settings.id}") {
            if (!isAdminEditing(runtime)) actionIncidents.updateRaidMotion(runtime)
        }
    }

    fun updatePlayerTimes() = tasks.guarded("farm_night_time") { special.updatePlayerTimes() }

    override fun updateVisuals() {
        guidance.refreshCompass()
        moles.refreshCompass()
        val runtimes = registry.snapshot()
        val tick = Bukkit.getCurrentTick()
        tasks.guarded("farm_cart_departures") { scene.updateDepartures(tick.toLong()) }
        runtimes.forEach { runtime -> tasks.guarded("farm_frost:${runtime.settings.id}") { frost.updateVisuals(runtime, tick) } }
        runtimes.forEach { runtime -> tasks.guarded("farm_tornado:${runtime.settings.id}") { tornado.update(runtime) } }
        runtimes.forEach { runtime -> tasks.guarded("farm_greenhouse:${runtime.settings.id}") { greenhouse.retireLegacy(runtime) } }
        delivery.updateCarriedDisplays(runtimes)
        foodDelivery.updateVisuals(runtimes)
        care.updateCarriedDisplays()
        processing.update(runtimes, Bukkit.getCurrentTick().toLong())
        barnFire.update(runtimes, Bukkit.getCurrentTick().toLong())
    }

    override fun tick(now: Long) {
        val runtimes = registry.snapshot()
        runtimes.forEach { runtime ->
            tasks.guarded("farm_perks:${runtime.settings.id}") { perks.tick(runtime) }
        }
        runtimes.forEach { runtime ->
            tasks.guarded("farm:${runtime.settings.id}") {
                foodDelivery.retryInactiveNight(runtime)
                if (isAdminEditing(runtime)) return@guarded
                if (shiftStart.isPending(runtime.settings.id)) return@guarded
                if (
                    runtime.state.phase !in setOf(FarmPhase.INCIDENT, FarmPhase.CARE) &&
                    incidentRecovery.pending(runtime)
                ) return@guarded
                if (runtime.state.phase == FarmPhase.COOLDOWN && runtime.state.preparationPatch.isNotEmpty()) return@guarded
                if (special.expireMarket(runtime, now)) return@guarded
                val result = FarmShiftEngine.tick(runtime.state, currentOrder(runtime), now)
                if (result.events.isNotEmpty()) transitions.apply(runtime, result, null)
                if (runtime.state.phase == FarmPhase.IDLE) {
                    val player = audience.players(runtime.region).firstOrNull() ?: return@guarded
                    shiftStart.start(runtime, player, now)
                    return@guarded
                }
                if (
                    runtime.state.phase == FarmPhase.PREPARATION && runtime.state.preparationReleased &&
                    carePlans.shouldUseSeeder(runtime)
                ) {
                    care.initializeAsync(runtime, audience.players(runtime.region).firstOrNull(), FarmCareType.SEEDER)
                }
                drought.ensure(runtime)
                pests.ensure(runtime)
                birds.ensure(runtime)
                foodDelivery.ensure(runtime, now)
                actionIncidents.ensure(runtime)
                special.ensure(runtime)
                processing.ensure(runtime)
                barnFire.ensure(runtime)
                frost.ensure(runtime)
                frost.update(runtime, now)
                pests.eatCrops(runtime)
                birds.eatCrops(runtime)
                care.updateDisease(runtime, now)
                care.reconcile(runtime)
                care.ensure(runtime)
                delivery.ensure(runtime)
                scene.ensure(runtime)
                ensureSupplies(runtime)
                field.maintainAsync(
                    runtime,
                    drought.hasActiveWater(runtime.settings.id),
                    care.irrigationDryPlots(runtime),
                )
            }
        }
    }

    fun updateHud(): MutableSet<ActivityBarKey> = hud.update(registry.snapshot())
        .also(moles::updateGuidance).also(guidance::updateCompass)

    fun hudRuntime(player: Player): FarmRuntime? =
        registry.at(player.location) ?: foodDelivery.participantRuntime(player, registry.snapshot())
        ?: actionIncidents.participantRuntime(player)
        ?: greenhouse.participantRuntime(player, registry.snapshot())

    override fun states(): Map<String, FarmShiftState> =
        registry.snapshot().associate { it.settings.id to it.state }

    override fun statuses(): List<ActivityStatus> = registry.snapshot().map { runtime ->
        val order = currentOrder(runtime)
        val done = order?.let(runtime.state::completed) ?: 0
        val total = order?.totalRequired ?: 0
        val progress = when (runtime.state.phase) {
            FarmPhase.PREPARATION -> "${runtime.state.preparationProgress}/${runtime.state.preparationRequired}"
            FarmPhase.PLANTING -> "${runtime.state.plantingProgress}/${runtime.state.preparationRequired}"
            FarmPhase.CARE -> if (runtime.state.careType == FarmCareType.SEEDER) {
                "${runtime.state.plantingProgress}/${runtime.state.preparationRequired}"
            } else {
                "${runtime.state.careProgress()}/${runtime.state.careRequired()}"
            }
            FarmPhase.INCIDENT -> "${runtime.state.incidentProgress}/${runtime.state.incidentRequired}"
            FarmPhase.DELIVERY -> "${runtime.state.deliveredCrates.size}/${runtime.settings.delivery.crates}"
            else -> "$done/$total"
        }
        ActivityStatus(kind, runtime.settings.id, "phase.farm.${runtime.state.phase.name.lowercase()}", progress)
    }

    override fun canAccess(player: Player): Boolean =
        registry.snapshot().any { access.hasAccess(player, it.settings.permission) }

    override fun onBreakHigh(event: BlockBreakEvent): Boolean = events.onBreakHigh(event)

    override fun onSwing(event: org.bukkit.event.player.PlayerAnimationEvent): Boolean = events.onSwing(event)

    override fun onInteract(event: PlayerInteractEvent, player: Player): Boolean =
        events.onInteract(event)

    override fun onMove(from: Location, to: Location, player: Player): Boolean =
        events.onMove(PlayerMoveEvent(player, from, to))

    override fun retainOnTeleport(player: Player, destination: org.bukkit.Location): Boolean = events.retainOnTeleport(player, destination)

    override fun releasePlayer(player: Player, reason: WorksitePlayerReleaseReason) {
        if (reason == WorksitePlayerReleaseReason.JOIN_STALE) events.onJoin(player)
        else events.onQuit(player, reason)
    }

    override fun isActive(identity: ServiceItemIdentity): Boolean =
        care.isServiceItemActive(identity) || special.isServiceItemActive(identity) ||
            actionIncidents.isActive(identity) || pests.isServiceItemActive(identity, registry.snapshot())

    override fun release(playerId: java.util.UUID, identity: ServiceItemIdentity, reason: WorksitePlayerReleaseReason) {
        care.releaseServiceItem(playerId, identity, reason)
        special.releaseServiceItem(playerId, identity, reason)
        actionIncidents.release(playerId, identity, reason)
    }

    override fun updateGuidance(expectedBars: MutableSet<ActivityBarKey>) {
        expectedBars += updateHud()
    }

    fun refreshPoint(runtime: FarmRuntime, kind: FarmPointKind, actor: Player, reason: String) {
        when (kind) {
            FarmPointKind.TOOL, FarmPointKind.SEEDS, FarmPointKind.WATER, FarmPointKind.ARCHERY,
            FarmPointKind.FIRE_EQUIPMENT,
            -> {
                val supply = when (kind) {
                    FarmPointKind.TOOL -> FarmSupplyKind.TOOL
                    FarmPointKind.SEEDS -> FarmSupplyKind.SEEDS
                    FarmPointKind.WATER -> FarmSupplyKind.WATER
                    FarmPointKind.ARCHERY -> FarmSupplyKind.ARCHERY
                    else -> FarmSupplyKind.FIRE
                }
                supplies.refresh(runtime, supply, { supplyPoint(runtime, it) }, reason)
            }
            FarmPointKind.FIREWOOD -> frost.refresh(runtime, reason)
            FarmPointKind.CRATES -> if (runtime.state.phase == FarmPhase.DELIVERY) {
                runtime.state = runtime.state.copy(
                    deliveryPosition = pointService.configured(runtime.settings.id, FarmPointKind.CRATES)?.let {
                        FarmDeliveryPosition(it.world, it.x, it.y, it.z)
                    } ?: placement.selectDeliveryAnchor(runtime, actor.location),
                )
                delivery.clear(runtime, reason)
                delivery.ensure(runtime)
                state.persistAsync()
            }
            FarmPointKind.CART, FarmPointKind.CUSTOMER -> {
                scene.clear(runtime, reason)
                scene.ensure(runtime)
            }
            FarmPointKind.RECEIVING -> {
                care.refreshPoint(runtime, FarmPointKind.PEN, reason)
                foodDelivery.refresh(runtime, reason)
            }
            FarmPointKind.FOOD_DELIVERY_PORTAL -> foodDelivery.refresh(runtime, reason)
            FarmPointKind.HIVE, FarmPointKind.IRRIGATION, FarmPointKind.COVERS,
            FarmPointKind.SCARECROWS, FarmPointKind.PEN, FarmPointKind.DITCH -> care.refreshPoint(runtime, kind, reason)
            FarmPointKind.RIVAL_FARM -> actionIncidents.clear(runtime, reason)
            FarmPointKind.PERK_VENDOR -> perks.refresh(runtime, reason)
            FarmPointKind.PROCESSING, FarmPointKind.PROCESSING_INPUT,
            FarmPointKind.PROCESSING_INPUT_2, FarmPointKind.PROCESSING_INPUT_3,
            FarmPointKind.PROCESSING_INPUT_4,
            FarmPointKind.PROCESSING_OUTPUT,
            -> processing.refresh(runtime, reason)
            FarmPointKind.TRAVEL -> Unit
        }
    }

    override fun cleanup(reason: String) {
        boards.close()
        registry.snapshot().forEach { it.pendingReplants.clear() }
        guidance.clearCompass()
        shiftStart.clearPending()
        orderCycle.clearPending()
        scene.cleanup(reason)
        special.cleanup(reason)
        actionIncidents.cleanup(reason)
        processing.cleanup(reason)
        barnFire.cleanup(reason)
        frost.cleanup(reason)
        tornado.cleanup()
        greenhouse.cleanup()
        supplies.cleanup(reason)
        delivery.cleanup(reason)
        pests.cleanup(reason)
        birds.cleanup(reason)
        foodDelivery.cleanup(reason)
        perks.cleanup(reason)
        care.cleanup(reason)
        blockRegistry.clear()
        field.clearCaches()
        fixedCrops.clearCache()
    }

    override fun emitGuidance() = guidance.emit()

    private fun reconcileLoadedBlockIndexes() {
        tasks.captureLoadedChunks { chunk ->
            registry.snapshot().forEach { runtime ->
                if (runtime.region.world === chunk.world) blockRegistry.reconcileChunk(runtime.blockIndexDefinition(), chunk)
            }
        }
    }

    private fun ensureSupplies(runtime: FarmRuntime) {
        supplies.ensure(runtime) { supplyPoint(runtime, it) }
        audience.players(runtime.region).filter {
            it.isOnline && !it.isDead && !access.isAdminEditing(it) && access.hasAccess(it, runtime.settings.permission)
        }.forEach { player ->
            if (!supplies.ensureRequired(runtime, player) &&
                access.allowInteraction("farm-equipment-full:${player.uniqueId}", 3_000L)
            ) audience.sendChat(player, MessageKey.FARM_ACTION_INVENTORY_FULL)
        }
    }

    private fun supplyPoint(runtime: FarmRuntime, kind: FarmSupplyKind): FarmPointPosition = points.resolve(
        runtime,
        when (kind) {
            FarmSupplyKind.TOOL -> FarmPointKind.TOOL
            FarmSupplyKind.SEEDS -> FarmPointKind.SEEDS
            FarmSupplyKind.WATER -> FarmPointKind.WATER
            FarmSupplyKind.ARCHERY -> FarmPointKind.ARCHERY
            FarmSupplyKind.FIRE -> FarmPointKind.FIRE_EQUIPMENT
        },
    )

    private fun isAdminEditing(runtime: FarmRuntime): Boolean =
        worldAdmin.hasEditingSessions && audience.players(runtime.region).any(worldAdmin::isEditing)

    private fun currentOrder(runtime: FarmRuntime) = runtime.state.orderId?.let(runtime.orders::get)
}
