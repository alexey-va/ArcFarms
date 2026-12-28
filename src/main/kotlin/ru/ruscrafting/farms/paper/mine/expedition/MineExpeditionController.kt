package ru.ruscrafting.farms.paper.mine.expedition

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import ru.ruscrafting.farms.paper.worksite.captureLoadedEntities
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.domain.MineIncidentType
import ru.ruscrafting.farms.domain.MineWorkshopHeat
import ru.ruscrafting.farms.domain.mine.expedition.*
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.MineRuntimeRegistry
import ru.ruscrafting.farms.paper.mine.incident.MineIncidentCoordinator
import ru.ruscrafting.farms.paper.navigation.MineExpeditionGate
import ru.ruscrafting.farms.paper.navigation.MineExpeditionGates
import ru.ruscrafting.farms.paper.navigation.MineExpeditionRoute
import ru.ruscrafting.farms.paper.worksite.*

internal const val MOTION_STEP_MILLIS = 400L

/** Off-site incidents share travel, journals, HUD and domain checkpoints with ordinary mine work. */
internal class MineExpeditionController(
    plugin: Plugin,
    private val registry: MineRuntimeRegistry,
    private val world: MineExpeditionWorld,
    private val incidents: MineIncidentCoordinator,
    private val travel: WorksiteExpeditionTravel,
    private val surfacePoint: (MineRuntime) -> Location?,
    private val access: WorksiteAccessPort,
    private val statePort: WorksiteStatePort,
    private val locale: ArcFarmsLocale?,
    private val clock: () -> Long,
    private val tasks: WorksiteTaskPort? = null,
    private val lift: ru.ruscrafting.farms.paper.mine.lift.MineLiftAccess? = null,
    private val markers: MineExpeditionMarkers = MineExpeditionMarkers(plugin),
) : MineExpeditionGates {
    private val announced = mutableMapOf<String, String>()
    private val factoryPresentation=MineFactoryPresentation(plugin,markers)
    private val editor = tasks?.let { MineFurnishingEditor(plugin,it,locale,world::allScenes,markers) }
    private val actions = MineExpeditionActions(plugin, locale)
    private val experiments = MineFactoryExperimentsController(plugin, markers, locale, ::fixturePosition)
    private val descentPresentation = MineDescentPresentation(plugin, markers)
    private val machinery = MineExpeditionMachinery(plugin, { scene, changes -> world.project(scene, changes) }) { scene,id,p ->
        editor?.position(scene,id,p) ?: p
    }
    private val drivers = MineExpeditionDrivers(machinery)
    private val projectedStage = mutableMapOf<String, MineExpeditionStage>()
    private data class FactoryResult(val until: Long, val model: String)
    private val factoryResults = mutableMapOf<Long, FactoryResult>()
    private var lastRetentionTick = 0L

    private fun entrances(runtime: MineRuntime) = surfacePoint(runtime)?.let {
        MineExpeditionPortalPolicy.entrances(it, runtime.region, lift?.floors().orEmpty())
            .filter { gate -> runtime.onShiftFloor(gate.at.blockY) }
    }.orEmpty()

    private fun nearestGate(runtime: MineRuntime, origin: Location) =
        MineExpeditionPortalPolicy.nearest(entrances(runtime), runtime.region, origin)?.at

    override fun gateFor(player: Player): MineExpeditionGate? {
        if (travel.busy(player)) return null
        return registry.snapshot().mapNotNull { runtime ->
            val incident = runtime.state.incident ?: return@mapNotNull null
            val kind = MineExpeditionEngine.kind(incident.type) ?: return@mapNotNull null
            if (!access.hasAccess(player, runtime.settings.permission)) return@mapNotNull null
            val surface = nearestGate(runtime, player.location) ?: return@mapNotNull null
            val scene = world.scene(runtime)
            if (scene != null && scene.contains(player.location)) return@mapNotNull null
            val ready = portalReady(runtime, scene)
            val route = MineExpeditionRoute(runtime.settings.id, runtime.state.sequence, incident.objectiveNonce, kind, ready)
            MineExpeditionGate(route, surface, runtime.region)
        }.maxByOrNull { it.route.ready }
    }

    private fun portalReady(runtime: MineRuntime, scene: MineExpeditionScene?): Boolean {
        val current = runtime.state.incident?.expedition ?: return false
        return scene != null && scene.ready && scene.placement.geometryVersion >= 2 &&
            scene.world === runtime.region.world && scene.completedAt == 0L && current.stage != MineExpeditionStage.COMPLETE
    }

    /** One local invitation per opening. Late arrivals have the same shortcut in their guidance and menu. */
    private fun invite(runtime: MineRuntime, scene: MineExpeditionScene) {
        val messages = locale ?: return
        val identity = scope(scene)
        if (announced.put(runtime.settings.id, identity) == identity) return
        for (player in runtime.region.world.players) {
            if (!runtime.region.contains(player.location) || player.gameMode == GameMode.SPECTATOR ||
                access.isAdminEditing(player) || !access.hasAccess(player, runtime.settings.permission)) continue
            val name = messages.renderPath("mine.incident-name.${scene.kind.name.lowercase()}", player)
            val go = render("route-join", player).clickEvent(ClickEvent.runCommand("/arcfarms expedition"))
            player.sendMessage(render("route-invite", player, mapOf("name" to name)).appendSpace().append(go))
        }
    }

    fun configured(runtime: MineRuntime): Boolean = entrances(runtime).isNotEmpty()
    fun available(type: MineIncidentType): Boolean = world.available(type)

    fun start(runtime: MineRuntime, type: MineIncidentType, now: Long): Boolean {
        if (world.allScenes().any { editor?.locked(it) == true && it.kind.name == type.name }) return false
        if (!MineExpeditionEngine.supports(type) || !configured(runtime) || !world.available(type)) return false
        if (!incidents.start(runtime, type, MineExpeditionEngine.required(type), now)) return false
        tick(runtime, now)
        return true
    }

    fun tick(runtime: MineRuntime, now: Long) {
        val incident = runtime.state.incident ?: return clearGateway(runtime)
        if (!MineExpeditionEngine.supports(incident.type)) return clearGateway(runtime)
        val surface = surfacePoint(runtime) ?: return
        val scene = world.ensure(runtime, surface, now)
        world.failure(runtime)?.let {
            retire(runtime)
            incidents.abort(runtime)
            return
        }
        val ready = portalReady(runtime, scene)
        val label = render(if (ready) "enter" else "preparing")
        markers.reconcile(gatewayScope(runtime), entrances(runtime).map {
            MineExpeditionMarkers.Target(it.id, it.at, Material.LODESTONE, label, glowing = ready)
        })
        if (ready && scene != null) invite(runtime, scene)
        if (scene?.ready == true) reconcileScene(runtime, scene, now)
    }

    fun process(): Int = world.process()

    /** Fast presentation lane also keeps large scene construction bounded across ticks. */
    fun updateVisuals(now: Long) {
        world.process()
        editor?.tick()
        registry.snapshot().forEach { runtime ->
            val scene = world.scene(runtime) ?: return@forEach
            if (scene.ready) reconcileScene(runtime, scene, now)
        }
        if (now - lastRetentionTick >= 1_000L) {
            lastRetentionTick = now
            reconcileRetained(now)
        }
    }

    private fun reconcileScene(runtime: MineRuntime, scene: MineExpeditionScene, now: Long) {
        val current = runtime.state.incident?.expedition ?: return
        if (scene.world.playerCount > 0) markers.reconcile("exit:${scene.journalSequence}", exitMarkers(scene))
        machinery.sync(scene, current).thenAccept { ready ->
            if (ready && world.scene(runtime) === scene && runtime.state.incident?.expedition == current)
                reconcileReadyScene(runtime, scene, current, now)
        }
    }

    private fun reconcileReadyScene(runtime: MineRuntime, scene: MineExpeditionScene, current: MineExpeditionState, now: Long) {
        val scope = scope(scene)
        val viewers = scene.world.players
        val players = viewers.filter { participant(runtime, scene, it) }
        experiments.tick(scope, scene, current, players, now) { player, step -> commit(runtime, scene, player, current, step) }
        if (runtime.state.incident?.expedition != current) return
        machinery.manualCrane(scene, experiments.cranePosition(scope))
        val pendingExperiment = MineFactoryExperiments.pending(current).isNotEmpty()
        if (MineFactoryProgram.usesConnectedCrusherLine(scene.plan)) {
            for (id in listOf("charge_transfer", "roller_transfer")) {
                machinery.turn(scene, id, actions.transferPhase(scope, id))
            }
        }
        if(current.stage==MineExpeditionStage.FACTORY_CRANE || current.stage==MineExpeditionStage.FACTORY_INSTALL) {
            val id=if(current.stage==MineExpeditionStage.FACTORY_CRANE) "crane_control" else "assembly_socket"
            machinery.turn(scene,id,actions.operationPhase(scope,id,now))
        }
        if (viewers.isNotEmpty() || modernDescent(scene) ||
            scene.kind == MineExpeditionKind.DRILLING_ARK && scene.placement.geometryVersion >= 3) {
            machinery.animate(scene, current, now, actions.claimed(scope, current.stage, 0), players)
        }
        projectStage(scene, current)
        val targets = targets(scene, current)
        if (!pendingExperiment) actions.tick(scope, scene, current, targets, players, now,
            { player, step -> commit(runtime, scene, player, current, step) },
            { id, radians ->
                if (viewers.isNotEmpty()) markers.rotate(scope, id, if(id.startsWith("control_") || id=="pour_console") {
                    if(radians>0.0) Math.PI else 0.0
                } else radians)
                machinery.turn(scene, if(id=="pour_console") "pour_control" else id, radians)
            })
        if (runtime.state.incident?.expedition != current) return
        val driver = drivers[scope]
        if (driver != null && driver.stage == current.stage && now >= driver.nextStepAt) {
            val player = players.firstOrNull { it.uniqueId == driver.playerId }
            val center = machinery.center(scene, current)
            if (player == null || center == null || player.location.distanceSquared(center) > 144.0 ||
                (driver.started && !machinery.riding(scene, player))) {
                drivers.stop(scope)
            } else {
                driver.nextStepAt = now + MOTION_STEP_MILLIS
                val step = MineExpeditionEngine.advanceMotion(current, machinery.motionSteps(scene, current))
                if (step.accepted) machinery.advance(scene, current, step.state, players, player).thenAccept { moved ->
                    // A driver can disconnect while the next block projection is being journalled.
                    if (drivers[scope] !== driver) {
                        if (moved && world.scene(runtime) === scene && runtime.state.incident?.expedition == current)
                            machinery.rollback(scene, current)
                        return@thenAccept
                    }
                    if (!moved) drivers.stop(scope)
                    else if (!participant(runtime, scene, player) || !commit(runtime, scene, player, current, step)) {
                        machinery.rollback(scene, current).thenRun { if (drivers[scope] === driver) drivers.stop(scope) }
                    } else driver.started = true
                }
            }
        }
        val latest = runtime.state.incident?.expedition ?: return
        if (latest.stage == MineExpeditionStage.FACTORY_HEAT &&
            !MineFactoryProgram.usesConnectedCrusherLine(scene.plan)) {
            val reheated = MineExpeditionEngine.reheat(latest, now)
            if (reheated != latest) {
                runtime.state = runtime.state.copy(incident = runtime.state.incident!!.copy(expedition = reheated))
                statePort.persistAsync()
            }
        }
        if (viewers.isEmpty()) return
        val activeTargets = (if (pendingExperiment) emptyList() else targets(scene, latest)).filterNot { target ->
            when (target.interaction) {
                MineExpeditionInteraction.PICKUP -> actions.pickupIndex(scope, latest, target) == null
                MineExpeditionInteraction.DELIVER -> target.target >= 0 &&
                    (MineFactoryProgram.usesConnectedCrusherLine(scene.plan) || modernDescent(scene)) &&
                    !actions.claimed(scope, latest.stage, target.target)
                else -> false
            }
        }
        val experimentTargets = experiments.targets(scene, latest, now)
        val visibleTargets = activeTargets.map { target -> marker(scene, latest, target, now) } + experimentTargets
        markers.reconcile("furnish:${scene.journalSequence}", MineExpeditionFurnishings.targets(
            scene, editor, visibleTargets.mapTo(hashSetOf()) { it.id },
        ))
        markers.reconcile(scope, visibleTargets)
        val pourSignal = if (actions.pourReady(scope, now)) Material.LIME_CONCRETE else Material.YELLOW_CONCRETE
        markers.signal(scope, "pour_console", pourSignal)
        markers.signal("furnish:${scene.journalSequence}", "pour_console", Material.GRAY_CONCRETE)
        factoryPresentation.tick(scene,latest,scope,now,machinery.turns(scene),
            actions.operationPhase(scope,"control_crusher_left",now)>0.0,
            actions.factoryHeat(scope))
        descentPresentation.tick(scene, latest, scope, now, machinery.turns(scene),
            moving = drivers[scope]?.started == true,
            pumpStarting = actions.operationPhase(scope, "core_valve_2", now) > 0.0,
            cellClaimed = actions.claimed(scope, MineExpeditionStage.DESCENT_POWER_CELLS, 0))
    }

    private fun marker(scene: MineExpeditionScene, state: MineExpeditionState, target: MineExpeditionObjective,
        now: Long): MineExpeditionMarkers.Target {
        val label = when {
            modernDescent(scene) -> when (target.id) {
                "counterweight_0" -> "control.descent-brake-jam"
                "counterweight_1" -> "control.descent-tension"
                "counterweight_2" -> "control.descent-brake-release"
                "power_supply" -> "control.descent-cell-source"
                "power_socket" -> "control.descent-cell-socket"
                "core_valve_0" -> "control.descent-intake"
                "core_valve_1" -> "control.descent-prime"
                "core_valve_2" -> "control.descent-pump-start"
                "drive" -> if (state.stage == MineExpeditionStage.DESCENT_ENGINE) "control.descent-up" else "control.descent-down"
                else -> "control.${target.id.replace(Regex("_[0-9]+$"), "")}"
            }
            MineFactoryProgram.usesConnectedCrusherLine(scene.plan) && target.id.startsWith("repair_supply_") -> "control.repair-pickup"
            MineFactoryProgram.usesConnectedCrusherLine(scene.plan) && target.id=="crusher_repair" -> "control.repair-install"
            MineFactoryProgram.usesConnectedCrusherLine(scene.plan) && state.stage==MineExpeditionStage.FACTORY_COAL -> when(target.id) {
                "fuel_supply" -> "control.charge-cart"
                "crusher_feed" -> "control.charge-load"
                "control_crusher_left" -> "control.charge-crush"
                "crushed_output" -> "control.mix-cart"
                else -> "control.mix-load"
            }
            state.stage == MineExpeditionStage.FACTORY_WATER && target.id.startsWith("control_pump_") -> "control.pump-start"
            state.stage == MineExpeditionStage.FACTORY_WATER && target.id.startsWith("control_crusher_") -> "control.crusher-start"
            state.stage == MineExpeditionStage.FACTORY_CRANE -> "control.crane-start"
            state.stage == MineExpeditionStage.FACTORY_HEAT -> {
                val heat = actions.factoryHeat(scope(scene))
                val connected = MineFactoryProgram.usesConnectedCrusherLine(scene.plan)
                when {
                    heat?.ready == true || (!connected && MineExpeditionEngine.canFinishHeat(state, now)) -> "heat-ready"
                    connected && heat?.running == true -> "heat-progress"
                    else -> "heat-start"
                }
            }
            state.stage == MineExpeditionStage.FACTORY_COAL && target.interaction == MineExpeditionInteraction.DELIVER -> "control.fuel-progress"
            state.stage == MineExpeditionStage.FACTORY_COAL && target.interaction == MineExpeditionInteraction.PICKUP -> "control.fuel-cart"
            target.interaction == MineExpeditionInteraction.POUR -> actions.pourLabel(scope(scene), now)
            target.interaction == MineExpeditionInteraction.CRANK -> "control.turn"
            target.interaction == MineExpeditionInteraction.VALVE -> "control.valve"
            else -> "control.${target.id.replace(Regex("_[0-9]+$"), "")}" 
        }
        val factoryHeat = actions.factoryHeat(scope(scene))
        val heatReady = if (MineFactoryProgram.usesConnectedCrusherLine(scene.plan)) {
            factoryHeat?.ready == true
        } else factoryHeat?.ready ?: MineExpeditionEngine.canFinishHeat(state, now)
        val material = if (state.stage == MineExpeditionStage.FACTORY_HEAT && heatReady)
            Material.LIME_DYE else MineExpeditionActions.material(target.material)
        val markerLabel = if (MineFactoryProgram.usesConnectedCrusherLine(scene.plan) &&
            state.stage == MineExpeditionStage.FACTORY_HEAT) {
            val heat = factoryHeat ?: MineWorkshopHeat()
            val heatKey = when {
                heat.ready -> "factory-heat-ready"
                heat.running -> "heat-progress"
                else -> "heat-start"
            }
            val path = if (heat.ready) "mine.expedition.$heatKey" else "mine.working.workshop.$heatKey"
            locale?.renderPath(path, null, mapOf(
                "progress" to Component.text((heat.progress * 100).toInt()),
                "temperature" to Component.text((heat.progress * 100).toInt()),
            )) ?: render(label, values = progressValues(state, now, factoryHeat) + actions.pourValues(scope(scene),now))
        } else render(label, values = progressValues(state, now, factoryHeat) + actions.pourValues(scope(scene),now))
        val fixture = MineExpeditionFurnishings.fixtures(scene).firstOrNull { it.id == target.id }
        return MineExpeditionMarkers.Target(target.id, scene.at(target.position), material,
            markerLabel, target.interaction == MineExpeditionInteraction.BREAK,
            model=if (target.interaction == MineExpeditionInteraction.BREAK || target.id == "drive") null
                else fixture?.model ?: MineExpeditionFurnishings.model(target.id,scene.kind,modernDescent(scene)),
            modelScale=fixture?.scale ?: 1f,
            yaw=editor?.yaw(scene,target.id) ?: fixture?.yaw ?: 0,
            interactive=target.interaction != MineExpeditionInteraction.BREAK)
    }

    private fun exitMarkers(scene: MineExpeditionScene): List<MineExpeditionMarkers.Target> = buildList {
        fun portal(id: String, at: Location) = MineExpeditionMarkers.Target("return_$id", MineExpeditionPortalPolicy.faceDescentLift(scene, at),
            Material.RECOVERY_COMPASS, render("exit"), glowing = scene.reserved || scene.completedAt != 0L)
        MineExpeditionPortalPolicy.returnStationIds(scene.plan).forEach { add(portal(it, scene.station(it))) }
        MineExpeditionPortalPolicy.landingReturns(scene.plan).forEach { (id, point) -> add(portal(id, scene.at(point))) }
    }

    fun onInteractEntity(event: PlayerInteractEntityEvent): Boolean {
        if (actions.owns(event.rightClicked)) { event.isCancelled = true; return true }
        if (event.isCancelled) return false
        val identity = markers.ownedIdentity(event.rightClicked) ?: return false
        event.isCancelled = true
        if (event.hand != EquipmentSlot.HAND || !near(event.player, event.rightClicked.location, 5.0)) return true
        val scope = identity.substringBeforeLast('/')
        val id = identity.substringAfterLast('/')
        if (scope.startsWith("exit:")) {
            world.allScenes().firstOrNull { "exit:${it.journalSequence}" == scope }?.let { exit(event.player, it) }
            return true
        }
        registry.snapshot().firstOrNull { gatewayScope(it) == scope }?.let { runtime ->
            enter(runtime, event.player, id)
            return true
        }
        world.retainedScenes().firstOrNull { scope(it) == scope }?.let { scene ->
            if (id.startsWith("return_")) { exit(event.player, scene); return true }
            val runtime = registry.byId(scene.zoneId) ?: return true
            interact(runtime, scene, event.player, id)
        }
        return true
    }

    fun onInteract(event: PlayerInteractEvent): Boolean {
        val block = event.clickedBlock ?: return false
        if (event.hand != EquipmentSlot.HAND || event.action != Action.RIGHT_CLICK_BLOCK) return false
        val scene = world.allScenes().firstOrNull { it.contains(block.location) } ?: return false
        val target = markers.nearest(block.location, "exit:${scene.journalSequence}")
            ?: markers.nearest(block.location, scope(scene)) ?: return false
        // Lever controls accept a direct hit on their own small interaction volume.
        if(target.model=="machine_console" || target.model=="factory_crane_panel" ||
            target.model?.startsWith("factory_crane_button_")==true) return false
        event.isCancelled = true
        if (!near(event.player, target.location, 5.0)) return true
        if (target.id.startsWith("return_")) exit(event.player, scene)
        else registry.byId(scene.zoneId)?.let { interact(it, scene, event.player, target.id) }
        return true
    }

    private fun interact(runtime: MineRuntime, scene: MineExpeditionScene, player: Player, id: String) {
        val current = runtime.state.incident?.expedition ?: return
        if (world.scene(runtime) !== scene || !scene.ready || !participant(runtime, scene, player) ||
            !access.allowInteraction("mine-expedition:${player.uniqueId}", 200L)) return
        if (MineFactoryExperiments.pending(current).isNotEmpty()) {
            val target = experiments.targets(scene, current, clock()).firstOrNull { it.id == id } ?: return
            if (!near(player, target.location, 5.0)) return
            experiments.interact(scope(scene), scene, current, player, id, clock()) { step -> commit(runtime, scene, player, current, step) }
            return
        }
        val target = targets(scene, current).firstOrNull { it.id == id } ?: return
        if (!near(player, scene.at(target.position), 5.0)) return
        actions.interact(scope(scene), scene, current, player, target, clock(),
            { step -> commit(runtime, scene, player, current, step) },
            {
                if (!drivers.start(scope(scene), scene, current, player, clock()))
                    guidanceHint(runtime, player, clock())?.let { player.sendActionBar(it) }
            })
    }

    fun onBreak(event: BlockBreakEvent): Boolean {
        val scene = world.allScenes().firstOrNull { it.contains(event.block.location) } ?: return false
        if (scene.reserved || scene.completedAt != 0L || access.isAdminEditing(event.player)) return false
        event.isCancelled = true
        event.isDropItems = false
        event.expToDrop = 0
        val runtime = registry.byId(scene.zoneId) ?: return true
        val current = runtime.state.incident?.expedition ?: return true
        if (world.scene(runtime) !== scene || !participant(runtime, scene, event.player)) return true
        val target = targets(scene, current).firstOrNull { it.interaction == MineExpeditionInteraction.BREAK &&
            it.position == scene.local(event.block.location) } ?: return true
        if (!near(event.player, event.block.location, 6.0)) return true
        val original = event.block.blockData.asString
        world.project(scene, mapOf(target.position to "minecraft:air"), isCurrent = {
            world.scene(runtime) === scene && runtime.state.incident?.expedition == current && event.player.isOnline
        }).thenAccept { applied ->
            if (applied && !commit(runtime, scene, event.player, current, MineExpeditionEngine.completeTarget(current, target.target, clock()))) {
                world.project(scene, mapOf(target.position to original))
                projectedStage.remove(scope(scene))
            }
        }
        return true
    }

    fun canMine(player: Player, block: Block): Boolean {
        val runtime = runtimeFor(player) ?: return false
        val scene = world.scene(runtime) ?: return false
        val current = runtime.state.incident?.expedition ?: return false
        return participant(runtime, scene, player) && targets(scene, current).any {
            it.interaction == MineExpeditionInteraction.BREAK && it.position == scene.local(block.location)
        }
    }

    private fun enter(runtime: MineRuntime, player: Player, id: String) {
        val gate = entrances(runtime).firstOrNull { it.id == id } ?: return
        if (!near(player, gate.at, 5.0) || !access.hasAccess(player, runtime.settings.permission) ||
            player.gameMode == GameMode.SPECTATOR) return
        val scene = world.scene(runtime)
        val current = runtime.state.incident?.expedition
        if (scene == null || current == null || !portalReady(runtime, scene)) {
            player.sendActionBar(render("preparing", player))
            return
        }
        val destination = arrival(scene, current)
        if (!scene.contains(destination) || !MineExpeditionPortalPolicy.safeArrival(destination) ||
            !MineExpeditionPortalPolicy.safeArrival(gate.returnAt)) {
            player.sendActionBar(render("preparing", player))
            return
        }
        val lease = scope(scene)
        travel.enter(WorksiteExpeditionTravel.EntryRequest(player, runtime.settings.id, runtime.state.sequence,
            runtime.settings.permission, gate.returnAt, destination), stillValid = {
                // Both the scene and a parked lift can move or be reassigned during the durable return write.
                val latest = runtime.state.incident?.expedition
                world.scene(runtime) === scene && scope(scene) == lease && portalReady(runtime, scene) &&
                    player.gameMode != GameMode.SPECTATOR && latest != null &&
                    near(player, gate.at, 5.0) && gate in entrances(runtime) &&
                    MineExpeditionPortalPolicy.safeArrival(gate.returnAt) &&
                    arrival(scene, latest) == destination && MineExpeditionPortalPolicy.safeArrival(destination)
            })
    }

    private fun arrival(scene: MineExpeditionScene, current: MineExpeditionState): Location {
        if (scene.kind != MineExpeditionKind.LAST_DESCENT)
            return MineExpeditionPortalPolicy.arrival(scene.kind, scene.station("entry"))
        val driving = drivers[scope(scene)]?.stage == current.stage
        val point = MineExpeditionPortalPolicy.descentArrival(scene.plan, current, driving)
        val at = scene.at(point)
        if (!driving && current.motionStep > 0 && modernDescent(scene) &&
            MineExpeditionEngine.action(current) == MineExpeditionAction.MOTION) {
            val control = targets(scene, current).single { it.id == "drive" }
            MineExpeditionPortalPolicy.faceLiftControl(at, scene.at(control.position))
        } else {
            at.yaw = if (MineExpeditionEngine.action(current) == MineExpeditionAction.MOTION) 180f else 90f
        }
        return at
    }

    private fun exit(player: Player, scene: MineExpeditionScene) {
        actions.release(player)
        experiments.release(player)
        drivers.release(player)
        if (travel.retains(player)) travel.exit(player) else travel.evacuatePlayer(player, scene.surface)
    }

    private fun commit(runtime: MineRuntime, scene: MineExpeditionScene, player: Player,
        before: MineExpeditionState, step: MineExpeditionStep): Boolean {
        val incident = runtime.state.incident ?: return false
        if (!step.accepted || incident.expedition != before || world.scene(runtime) !== scene) return false
        val delta = MineExpeditionEngine.progressDelta(incident.type, before, step.state)
        val next = runtime.state.copy(incident = incident.copy(expedition = step.state))
        if (delta > 0) {
            if (!incidents.work(runtime, player, delta, next).accepted) return false
            player.world.playSound(player.location, Sound.BLOCK_COPPER_BULB_TURN_ON, 0.8f, 1f)
        } else {
            runtime.state = next
            statePort.persistAsync()
        }
        if (step.state.stage != before.stage) {
            drivers.stop(scope(scene))
            actions.clear(scope(scene))
            experiments.clear(scope(scene))
            machinery.sync(scene, step.state)
        }
        if (step.finished) {
            world.markCompleted(scene, clock())
            clearScene(scene)
            clearGateway(runtime)
            if (scene.kind == MineExpeditionKind.DEAD_FACTORY) {
                factoryResults[scene.journalSequence] = FactoryResult(clock() + 12_000L, "finished_gear")
                showFactoryResult(scene, clock(), first = true)
            } else scene.world.players.filter { scene.contains(it.location) }.toList().forEach { exit(it, scene) }
        }
        return true
    }

    private fun projectStage(scene: MineExpeditionScene, current: MineExpeditionState) {
        if (projectedStage[scope(scene)] == current.stage) return
        val center = machinery.localCenter(scene, current)
        val changes = linkedMapOf<ExpeditionPoint, String>()
        if (scene.kind == MineExpeditionKind.DRILLING_ARK) {
            (0..2).forEach { index -> changes[center.offset(index - 1, 1, 8)] =
                if (current.stage == MineExpeditionStage.ARK_JAM && index !in current.completed) "minecraft:tuff" else "minecraft:air" }
        }
        if (modernDescent(scene) && current.stage == MineExpeditionStage.DESCENT_COUNTERWEIGHTS) {
            changes[scene.plan.stations.getValue("counterweight_0").offset(dz = -2)] =
                if (0 in current.completed) "minecraft:air" else "minecraft:stone"
        }
        world.project(scene, changes, isCurrent = {
            registry.byId(scene.zoneId)?.let { world.scene(it) === scene && it.state.incident?.expedition == current } == true
        }).thenAccept { applied -> if (applied) projectedStage[scope(scene)] = current.stage }
    }

    fun participants(): Collection<Player> = world.retainedScenes().flatMap { scene ->
        scene.world.players.filter { scene.contains(it.location) }
    }.distinctBy(Player::getUniqueId)

    fun runtimeFor(player: Player): MineRuntime? = world.retainedScenes().firstOrNull { scene ->
        scene.contains(player.location) && registry.byId(scene.zoneId)?.let { world.scene(it) === scene } == true
    }?.let { registry.byId(it.zoneId) }

    fun guidanceHint(runtime: MineRuntime, player: Player, now: Long): Component? {
        val incident = runtime.state.incident?.takeIf { MineExpeditionEngine.supports(it.type) } ?: return null
        val current = incident.expedition
        val scene = world.scene(runtime)
        if (scene?.ready != true || current == null) return render("preparing", player)
        if (!scene.contains(player.location)) return render("enter-hint", player)
        val session = scope(scene)
        experiments.hint(session, player, current, now)?.let { return it }
        val connected = MineFactoryProgram.usesConnectedCrusherLine(scene.plan)
        val lineHeat = connected && current.stage == MineExpeditionStage.FACTORY_HEAT
        val heat = if (lineHeat) actions.factoryHeat(session) else null
        if (heat?.ready == true) {
            return locale?.renderPath("mine.expedition.factory-heat-ready", player, mapOf(
                "progress" to Component.text((heat.progress * 100).toInt()),
            )) ?: render("heat-ready", player)
        }
        actions.hint(session, player, now)?.let { return it }
        return when {
            connected && MineFactoryProgram.chargeTransferPending(current) -> render("line.auto-feed", player)
            connected && current.stage == MineExpeditionStage.FACTORY_WATER -> render("line.start", player)
            connected && current.stage == MineExpeditionStage.FACTORY_COAL -> {
                val checkpoint = targets(scene, current).firstOrNull()?.target?.coerceAtLeast(0) ?: 2
                val suffix = if (actions.carrying(player, session)) "-carry" else ""
                render("line.charge-$checkpoint$suffix", player)
            }
            MineFactoryProgram.pressTransferPending(scene.plan, current) -> render("line.auto-press", player)
            actions.carrying(player, session) -> render(if (current.stage == MineExpeditionStage.FACTORY_COAL) "fuel-carry" else if(current.stage == MineExpeditionStage.FACTORY_INSTALL) "iron-cart-carry" else "carry", player)
            current.stage == MineExpeditionStage.FACTORY_WATER -> render("program.${current.factoryProgram}", player)
            current.stage == MineExpeditionStage.FACTORY_COAL -> render("fuel-progress", player, progressValues(current, now))
            lineHeat -> {
                val key = if (heat?.running == true) "heat-progress" else "heat-start"
                val percent = Component.text(((heat?.progress ?: 0.0) * 100).toInt())
                locale?.renderPath("mine.working.workshop.$key", player, mapOf(
                    "progress" to percent, "temperature" to percent,
                )) ?: Component.text(key)
            }
            modernDescent(scene) -> render("stage.descent_v4_${current.stage.name.removePrefix("DESCENT_").lowercase()}", player)
            current.stage == MineExpeditionStage.FACTORY_HEAT -> render(
                if (MineExpeditionEngine.canFinishHeat(current, now)) "heat-ready" else "heat-progress", player, progressValues(current, now))
            else -> render("stage.${current.stage.name.lowercase()}", player)
        }
    }

    fun guidanceTargets(runtime: MineRuntime, player: Player): List<WorksiteGuidanceTarget> {
        val scene = world.scene(runtime)
        val current = runtime.state.incident?.expedition
        val origin = player.location
        val positions = if (scene == null || current == null || !scene.contains(origin)) {
            listOfNotNull(nearestGate(runtime, origin)?.let { "entry" to it })
        } else if (MineFactoryExperiments.pending(current).isNotEmpty()) {
            experiments.targets(scene, current, clock()).filter { it.glowing }
                .sortedBy { it.location.distanceSquared(origin) }.take(3).map { it.id to it.location }
        } else {
            val session = scope(scene)
            targets(scene, current).filter { actions.guides(session, current, player, it) }
                .map { it.id to scene.at(it.position) }.sortedBy { it.second.distanceSquared(origin) }.take(3)
        }
        return positions.map { (id, at) -> WorksiteGuidanceTarget("expedition_$id", ObjectiveTargetRole("expedition"),
            at, Color.fromRGB(255, 187, 77), columnParticles = 1, columnStep = 0.05) }
    }

    private fun reconcileRetained(now: Long) {
        val readyScenes = world.allScenes().filter { it.ready }
        markers.retainSites(readyScenes.mapTo(hashSetOf()) { it.journalSequence })
        readyScenes.forEach { scene ->
            if (scene.world.playerCount == 0) return@forEach
            markers.reconcile("exit:${scene.journalSequence}", exitMarkers(scene))
            if (scene.reserved) markers.reconcile("furnish:${scene.journalSequence}", MineExpeditionFurnishings.targets(
                scene, editor, emptySet(),
            ))
        }
        world.retainedScenes().forEach { scene ->
            val runtime = registry.byId(scene.zoneId)
            if (runtime != null && world.scene(runtime) === scene) return@forEach
            if (!scene.ready) return@forEach
            if (scene.completedAt == 0L) world.markCompleted(scene, now)
            if (showFactoryResult(scene, now)) return@forEach
            clearScene(scene)
            val occupants = scene.world.players.filter { scene.contains(it.location) && travel.retains(it) }
            occupants.forEach { exit(it, scene) }
            if (occupants.none { travel.retains(it) }) world.releaseStatic(scene)

        }
    }

    private fun showFactoryResult(scene: MineExpeditionScene, now: Long, first: Boolean = false): Boolean {
        val completed = factoryResults[scene.journalSequence] ?: return false
        val until = completed.until
        if (now >= until) { factoryResults.remove(scene.journalSequence); return false }
        if (scene.world.playerCount == 0) return true
        val base = scene.plan.stations.getValue("assembly_socket")
        val yaw = editor?.yaw(scene, "assembly_socket") ?: 0
        val angle = Math.toRadians(yaw.toDouble())
        // Stand the finished gear on the front of the bench, clear of the raised ram.
        val result = scene.at(editor?.position(scene, "assembly_socket", base) ?: base)
            .add(kotlin.math.sin(angle) * 1.4, 1.5, kotlin.math.cos(angle) * 1.4)
        markers.reconcile("furnish:${scene.journalSequence}", MineExpeditionFurnishings.targets(
            scene, editor, emptySet(),
        ))
        markers.reconcile("result:${scene.journalSequence}", listOf(MineExpeditionMarkers.Target(
            "finished_product", result, Material.IRON_BLOCK, render("result-label"), model = completed.model, yaw = yaw)))
        markers.reconcile("exit:${scene.journalSequence}", exitMarkers(scene))
        scene.world.players.filter { scene.contains(it.location) }.forEach {
            it.sendActionBar(render("result-return", it, mapOf("seconds" to Component.text(((until - now + 999) / 1000).toString()))))
        }
        factoryPresentation.finished(result, first)
        return true
    }

    fun retire(runtime: MineRuntime) {
        world.scene(runtime)?.let { scene ->
            factoryResults.remove(scene.journalSequence)
            if (scene.completedAt == 0L) world.markCompleted(scene, clock())
            clearScene(scene)
            scene.world.players.filter { scene.contains(it.location) && travel.retains(it) }.toList().forEach { exit(it, scene) }
        } ?: world.retireUnbuilt(runtime)
        clearGateway(runtime)
    }

    fun retains(player: Player, destination: Location): Boolean = travel.isAuthorized(player, destination) ||
        world.allScenes().any { it.contains(destination) && travel.retains(player) }
    fun protects(location: Location): Boolean = world.protects(location)
    fun recover(player: Player) = travel.recover(player)
    fun onChunkLoad(chunk: Chunk) { world.onChunkLoad(chunk); markers.onChunkLoad(chunk); actions.removeOrphans(chunk.entities.asIterable()) }
    fun protects(entity: org.bukkit.entity.Entity) = actions.owns(entity)
    fun reconcileLoaded() {
        editor?.initialize()
        if (tasks != null) tasks.captureLoadedEntities { actions.removeOrphans(listOf(it)) }
        else actions.removeOrphans(Bukkit.getWorlds().flatMap { it.entities })
        val runtime = registry.snapshot().firstOrNull(::configured)
        runtime?.let { world.configure(it, requireNotNull(surfacePoint(it))) }
        world.initialize(runtime != null, maintenance = true)
    }
    fun editFurnishings(player: Player, action: String?) {
        if (!player.hasPermission("arcfarms.admin")) return
        val kind=MineExpeditionKind.entries.firstOrNull { it.name.equals(action,true) }
        if(kind==null) { editor?.command(player,action);return }
        val scene=world.allScenes().firstOrNull { it.kind==kind && it.ready && it.reserved && editor?.locked(it)!=true }
        if(scene==null) { player.sendMessage(locale?.renderPath("admin.expeditions.editor.idle-only",player) ?: Component.empty());return }
        val target=scene.station("entry")
        if(!target.block.isPassable || !target.clone().add(0.0,1.0,0.0).block.isPassable) return
        travel.enter(WorksiteExpeditionTravel.EntryRequest(player,scene.journalOwner,scene.journalSequence,
            "arcfarms.admin",player.location.clone(),target),onEntered={ editor?.command(player,null) },
            stillValid={ scene.ready && scene.reserved && editor?.locked(scene)!=true })
    }
    fun configureFactoryExperiments(zoneId: String, preset: String): Boolean =
        registry.byId(zoneId)?.let { world.configureFactoryExperiments(it.settings.id, preset) } ?: false
    fun stockStatus(): List<MineExpeditionStockStatus> = world.stockStatus()
    fun rebuildStock(kind: ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind?): Int = world.rebuildStock(kind)

    fun releasePlayer(player: Player, reason: WorksitePlayerReleaseReason) {
        actions.release(player); experiments.release(player); drivers.release(player)
        when (reason) {
            WorksitePlayerReleaseReason.QUIT, WorksitePlayerReleaseReason.DEATH,
            WorksitePlayerReleaseReason.RELOAD, WorksitePlayerReleaseReason.SHUTDOWN -> travel.quit(player)
            else -> travel.reconcile(player, inside = false)
        }
    }

    fun beforeReload() { cleanupVisuals(); world.beforeReload() }
    fun cleanup(shutdown: Boolean = false) { cleanupVisuals(); if (shutdown) { editor?.close(); world.close() } else world.beforeReload() }
    private fun cleanupVisuals() { announced.clear(); factoryResults.clear(); factoryPresentation.cleanup(); descentPresentation.cleanup(); editor?.cancelPreviews(); actions.cleanup(); experiments.cleanup(); markers.cleanup(); machinery.cleanup(); drivers.clear(); projectedStage.clear() }
    private fun clearScene(scene: MineExpeditionScene) {
        markers.clear("result:${scene.journalSequence}")
        factoryPresentation.clear(scene)
        markers.clear(scope(scene)); descentPresentation.clear(scene); actions.clear(scope(scene)); experiments.clear(scope(scene)); machinery.clear(scene)
        drivers.stop(scope(scene)); projectedStage.remove(scope(scene))
    }
    private fun clearGateway(runtime: MineRuntime) {
        announced.remove(runtime.settings.id)
        markers.clear(gatewayScope(runtime))
    }
    private fun targets(scene: MineExpeditionScene, state: MineExpeditionState) =
        MineExpeditionObjectives.targets(scene.plan, state, machinery.localCenter(scene, state)).map { target ->
            if (target.interaction == MineExpeditionInteraction.BREAK || target.id=="drive") target
            else target.copy(position=editor?.position(scene,target.id,target.position) ?: target.position)
        }

    private fun modernDescent(scene: MineExpeditionScene): Boolean =
        scene.kind == MineExpeditionKind.LAST_DESCENT && scene.placement.geometryVersion >= 4
    private fun fixturePosition(scene: MineExpeditionScene, id: String, offset: Vector): Location? {
        val fixture = MineExpeditionFurnishings.fixtures(scene).firstOrNull { it.id == id } ?: return null
        val point = editor?.position(scene, id, fixture.at) ?: fixture.at
        val yaw = editor?.yaw(scene, id) ?: fixture.yaw
        val shifted = Quaternionf().rotateY(Math.toRadians(yaw.toDouble()).toFloat())
            .transform(Vector3f(offset.x.toFloat(), offset.y.toFloat(), offset.z.toFloat()).mul(fixture.scale))
        return scene.at(point).add(shifted.x.toDouble(), shifted.y.toDouble(), shifted.z.toDouble())
            .also { it.yaw = yaw.toFloat() }
    }
    private fun participant(runtime: MineRuntime, scene: MineExpeditionScene, player: Player): Boolean =
        player.isOnline && !player.isDead && player.gameMode != GameMode.SPECTATOR && !access.isAdminEditing(player) &&
            access.hasAccess(player, runtime.settings.permission) && scene.contains(player.location) &&
            travel.record(player)?.let { it.zoneId == scene.zoneId && it.sequence == scene.sequence } == true
    private fun near(player: Player, location: Location, radius: Double): Boolean =
        player.world === location.world && player.location.distanceSquared(location) <= radius * radius
    private fun progressValues(state: MineExpeditionState, now: Long, heat: MineWorkshopHeat? = null): Map<String, Component> = mapOf(
        "count" to Component.text(state.completed.size),
        "total" to Component.text(MineExpeditionEngine.targetCount(state)),
        "seconds" to Component.text(((state.heatStartedAt + MineExpeditionEngine.HEAT_MILLIS - now).coerceAtLeast(0) + 999) / 1000),
        "temperature" to Component.text(((heat?.progress ?: 0.0) * 100).toInt()),
        "progress" to Component.text(((heat?.progress ?: 0.0) * 100).toInt()),
    )
    private fun render(key: String, player: Player? = null, values: Map<String, Component> = emptyMap()): Component =
        locale?.renderPath("mine.expedition.$key", player, values) ?: Component.text(key)
    private fun scope(scene: MineExpeditionScene) = "${scene.zoneId}:${scene.sequence}:${scene.objectiveNonce}"
    private fun gatewayScope(runtime: MineRuntime) = "gate:${runtime.settings.id}"

    private companion object {
        const val MIN_RETAIN_MILLIS = 60_000L
        const val MAX_RETAIN_MILLIS = 300_000L
        const val WARNING_MILLIS = 15_000L
    }
}
