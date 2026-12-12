package ru.ruscrafting.farms.paper.mine.expedition

import io.papermc.paper.entity.TeleportFlag
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.entity.Interaction
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.ruscrafting.farms.domain.mine.expedition.ExpeditionPoint
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionKind
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionEngine
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionMachines
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionMotion
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionPlan
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionStage
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionState
import ru.ruscrafting.farms.domain.mine.expedition.MineFactoryLine
import ru.ruscrafting.farms.domain.mine.expedition.MineFactoryProgram
import kotlin.math.abs
import kotlin.math.sin
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * Paper owner for the few native entities that make an expedition machine
 * readable. The real machine body is always projected through [project], so
 * the prepared-scene journal remains the only owner of block mutations.
 */
internal class MineExpeditionMachinery(
    private val plugin: Plugin,
    private val project: (MineExpeditionScene, Map<ExpeditionPoint, String>) -> CompletableFuture<Boolean>,
    private val furnishingPoint: (MineExpeditionScene,String,ExpeditionPoint) -> ExpeditionPoint = { _,_,p -> p },
) {
    private data class SceneKey(val world: String, val zone: String, val sequence: Long, val nonce: Long)

    private data class Runtime(
        val key: SceneKey,
        val seats: MutableMap<UUID, Interaction> = linkedMapOf(),
        val displays: MutableMap<String, BlockDisplay> = linkedMapOf(),
        var ark: MineArkPresentation? = null,
        var projectedCenter: ExpeditionPoint? = null,
        var center: ExpeditionPoint? = null,
        var lastParticleAt: Long = 0L,
        var manualCrane: Location? = null,
        val crankAngles: MutableMap<String, Double> = linkedMapOf(),
    )

    private val runtimes = linkedMapOf<SceneKey, Runtime>()
    private val pending = ConcurrentHashMap.newKeySet<SceneKey>()
    private val machineKey = NamespacedKey(plugin, "mine_expedition_machine")
    private val roleKey = NamespacedKey(plugin, "mine_expedition_machine_role")
    private val zoneKey = NamespacedKey(plugin, "mine_expedition_machine_zone")
    private val sequenceKey = NamespacedKey(plugin, "mine_expedition_machine_sequence")
    private val nonceKey = NamespacedKey(plugin, "mine_expedition_machine_nonce")

    /** Rebuilds visual state after reload and journals a stopped machine body. */
    fun sync(scene: MineExpeditionScene, state: MineExpeditionState): CompletableFuture<Boolean> {
        if (!scene.ready || !scene.contains(scene.at(scene.plan.spawn))) return CompletableFuture.completedFuture(false)
        val local = localCenter(scene, state)
        val runtime = runtime(scene, state, local) ?: return CompletableFuture.completedFuture(false)
        if (runtime.key in pending) return CompletableFuture.completedFuture(false)
        if (runtime.seats.isNotEmpty() && runtime.projectedCenter != local) return rollback(scene, state)
        if (runtime.projectedCenter == local) return CompletableFuture.completedFuture(true)
        val blueprint = translatedBlueprint(scene, runtime.projectedCenter, local)
        if (blueprint.isEmpty()) {
            runtime.center = local
            return CompletableFuture.completedFuture(true)
        }
        pending += runtime.key
        return project(scene, blueprint).thenApply { applied ->
            if (!applied || runtimes[runtime.key] !== runtime) false
            else { runtime.projectedCenter = local; runtime.center = local; true }
        }.whenComplete { _, _ -> pending.remove(runtime.key) }
    }

    /** The optional crane controller moves the existing billet and its existing chain together. */
    fun manualCrane(scene: MineExpeditionScene, position: Location?) {
        val runtime = runtimes[SceneKey(scene.world.name, scene.zoneId, scene.sequence, scene.objectiveNonce)] ?: return
        runtime.manualCrane = position?.takeIf { it.world === scene.world && scene.contains(it) &&
            it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }?.clone()
    }

    /** Player-facing center used by guidance and objective placement. */
    fun localCenter(scene: MineExpeditionScene, state: MineExpeditionState): ExpeditionPoint = when (state.stage) {
        MineExpeditionStage.DESCENT_MIDDLE,
        MineExpeditionStage.DESCENT_BOTTOM,
            -> MineExpeditionMotion.position(scene.plan, state)
        MineExpeditionStage.DESCENT_COUNTERWEIGHTS,
        MineExpeditionStage.DESCENT_POWER_CELLS,
            -> scene.plan.stations.getValue("lift_middle")
        MineExpeditionStage.DESCENT_CORE_VALVES,
            -> scene.plan.stations.getValue("lift_bottom")
        MineExpeditionStage.DESCENT_ENGINE -> if (MineExpeditionEngine.isModernLastDescent(state))
            MineExpeditionMotion.position(scene.plan, state) else scene.plan.stations.getValue("lift_bottom")

        MineExpeditionStage.ARK_FUEL -> scene.plan.stations.getValue("ark_start")
        MineExpeditionStage.ARK_FORK -> MineExpeditionMotion.position(scene.plan, state)
        MineExpeditionStage.ARK_BRANCH,
        MineExpeditionStage.ARK_JAM,
        MineExpeditionStage.ARK_COOLANT,
            -> scene.plan.stations.getValue("ark_mid")
        MineExpeditionStage.ARK_CHAMBER,
        MineExpeditionStage.ARK_HOME,
            -> MineExpeditionMotion.position(scene.plan, state)
        MineExpeditionStage.ARK_CORES,
            -> scene.plan.stations.getValue("ark_end")

        MineExpeditionStage.FACTORY_WATER,
        MineExpeditionStage.FACTORY_COAL,
        MineExpeditionStage.FACTORY_HEAT,
        MineExpeditionStage.FACTORY_POUR,
        MineExpeditionStage.FACTORY_CRANE,
        MineExpeditionStage.FACTORY_INSTALL,
            -> scene.plan.stations.getValue("crane_control")
        MineExpeditionStage.COMPLETE -> when (scene.kind) {
            MineExpeditionKind.LAST_DESCENT -> if (MineExpeditionEngine.isModernLastDescent(state))
                scene.plan.stations.getValue("lift_top") else scene.plan.stations.getValue("lift_bottom")
            MineExpeditionKind.DRILLING_ARK -> scene.plan.stations.getValue("ark_start")
            MineExpeditionKind.DEAD_FACTORY -> scene.plan.stations.getValue("crane_control")
        }
    }

    fun center(scene: MineExpeditionScene, state: MineExpeditionState): Location? = scene.at(localCenter(scene, state))

    fun motionSteps(scene: MineExpeditionScene, state: MineExpeditionState): Int =
        if (isMotion(state, scene)) MineExpeditionMotion.steps(scene.plan, state) else 0

    /**
     * Projects the target machine first, then moves the native seats with
     * RETAIN_PASSENGERS. No player is teleported by this class.
     */
    fun advance(
        scene: MineExpeditionScene,
        before: MineExpeditionState,
        after: MineExpeditionState,
        participants: Collection<Player>,
        driver: Player,
    ): CompletableFuture<Boolean> {
        if (!scene.ready || !isMotion(before, scene) || before.placement != after.placement) return CompletableFuture.completedFuture(false)
        val oldCenter = localCenter(scene, before)
        val target = targetAfter(scene.plan, before, after)
        if (target == oldCenter && before.stage == after.stage) return CompletableFuture.completedFuture(false)
        val runtime = runtime(scene, before, oldCenter) ?: return CompletableFuture.completedFuture(false)
        val playerList = participants.filter { player ->
            player.isOnline && onDeck(scene, player.location, oldCenter) &&
                (player.vehicle == null || player.vehicle === runtime.seats[player.uniqueId])
        }
        if (driver !in playerList) return CompletableFuture.completedFuture(false)
        val boarded = mutableListOf<Player>()
        for (player in playerList) {
            val carrier = runtime.seats.getOrPut(player.uniqueId) { spawnCarrier(scene, player.location) }
            if (player.vehicle == null) {
                if (!carrier.addPassenger(player)) {
                    release(player)
                    boarded.forEach(::release)
                    return CompletableFuture.completedFuture(false)
                }
                boarded += player
            }
        }

        if (!pending.add(runtime.key)) { boarded.forEach(::release); return CompletableFuture.completedFuture(false) }
        val targetBlocks = translatedBlueprint(scene, oldCenter, target)
        val projected = if (targetBlocks.isEmpty()) CompletableFuture.completedFuture(true) else project(scene, targetBlocks)
        return projected.thenCompose { applied ->
            if (!applied || runtimes[runtime.key] !== runtime) {
                if (runtimes[runtime.key] === runtime) boarded.forEach(::release)
                return@thenCompose CompletableFuture.completedFuture(false)
            }
            val previousSeats = runtime.seats.values.associateWith { it.location.clone() }
            val delta = scene.at(target).toVector().subtract(scene.at(oldCenter).toVector())
            val moved = riding(scene, driver) && previousSeats.keys.all { seat ->
                seat.teleport(seat.location.clone().add(delta), TeleportFlag.EntityState.RETAIN_PASSENGERS)
            }
            if (moved) {
                runtime.center = target
                runtime.projectedCenter = target
                CompletableFuture.completedFuture(true)
            } else {
                val rollback = translatedBlueprint(scene, target, oldCenter)
                val restored = if (rollback.isEmpty()) CompletableFuture.completedFuture(true) else project(scene, rollback)
                restored.thenApply { restoredBody ->
                    if (runtimes[runtime.key] === runtime) {
                        runtime.projectedCenter = if (restoredBody) oldCenter else target
                        if (restoredBody) runtime.center = oldCenter
                        previousSeats.forEach { (seat, location) -> if (seat.isValid) seat.teleport(location, TeleportFlag.EntityState.RETAIN_PASSENGERS) }
                        boarded.forEach(::release)
                    }
                    false
                }
            }
        }.whenComplete { _, _ -> pending.remove(runtime.key) }
    }

    /** Restore a rejected domain step without separating passengers from the deck. */
    fun rollback(scene: MineExpeditionScene, state: MineExpeditionState): CompletableFuture<Boolean> {
        val runtime = runtimes[key(scene)] ?: return CompletableFuture.completedFuture(true)
        val target = localCenter(scene, state)
        val previous = runtime.projectedCenter ?: return CompletableFuture.completedFuture(true)
        if (previous == target) return CompletableFuture.completedFuture(true)
        if (!pending.add(runtime.key)) return CompletableFuture.completedFuture(false)
        return project(scene, translatedBlueprint(scene, previous, target)).thenApply { applied ->
            if (!applied || runtimes[runtime.key] !== runtime) false else {
                val delta = scene.at(target).toVector().subtract(scene.at(previous).toVector())
                runtime.seats.values.forEach { seat -> seat.teleport(seat.location.clone().add(delta), TeleportFlag.EntityState.RETAIN_PASSENGERS) }
                runtime.center = target
                runtime.projectedCenter = target
                park(scene)
                true
            }
        }.whenComplete { _, _ -> pending.remove(runtime.key) }
    }

    /** Bounded visual animation; factory effects are sparse particles, not entity spam. */
    fun animate(scene: MineExpeditionScene, state: MineExpeditionState, now: Long, cargoClaimed: Boolean = false,
        players: Collection<Player> = emptyList()) {
        if (!scene.ready) return
        val local = localCenter(scene, state)
        val runtime = runtime(scene, state, local) ?: return
        if (scene.kind == MineExpeditionKind.DRILLING_ARK && scene.placement.geometryVersion >= 3) {
            if (players.isEmpty()) {
                runtime.ark?.close()
                runtime.ark = null
                return
            }
            val ark = runtime.ark ?: MineArkPresentation(plugin).also { runtime.ark = it }
            ark.tick(scene, local, state, now, players)
            return
        }
        positionDisplays(scene, runtime, local, state, now, cargoClaimed)
        val phase = (now % ANIMATION_PERIOD).toDouble() / ANIMATION_PERIOD * Math.PI * 2.0
        if (scene.kind == MineExpeditionKind.DEAD_FACTORY && !MineFactoryProgram.usesConnectedCrusherLine(scene.plan) &&
            scene.placement.geometryVersion<3 && now - runtime.lastParticleAt >= PARTICLE_PERIOD &&
            state.stage != MineExpeditionStage.FACTORY_WATER) {
            runtime.lastParticleAt = now
            val furnace = scene.at(if(scene.placement.geometryVersion>=3) furnishingPoint(scene,"decor_furnace_left",ExpeditionPoint(-17,12,-13)) else ExpeditionPoint(14,11,1))
            scene.world.spawnParticle(Particle.SMALL_FLAME, furnace.add(0.0, 4.0, 0.0), 2, 0.16, 0.24, 0.16, 0.0)
            val wheel = scene.at(if(scene.placement.geometryVersion>=3) furnishingPoint(scene,"decor_waterwheel",ExpeditionPoint(0,11,-23)) else ExpeditionPoint(-15,11,0))
            scene.world.spawnParticle(Particle.DRIPPING_WATER, wheel.add(0.0, sin(phase) * 0.5, 0.0), 1, 0.08, 0.08, 0.08, 0.0)
            val molten = scene.at(if(scene.placement.geometryVersion>=3) furnishingPoint(scene,"pour_control",ExpeditionPoint(17,5,-6)) else ExpeditionPoint(12,5,-6))
            scene.world.spawnParticle(Particle.FLAME, molten.add(0.0, 0.12, 0.0), 1, 0.14, 0.02, 0.14, 0.0)
        }
    }

    /** Explicit departure path for a player who dismounts or leaves the activity. */
    fun release(player: Player) {
        runtimes.values.forEach { runtime -> runtime.seats.remove(player.uniqueId)?.let(::removeSeat) }
    }

    private fun removeSeat(seat: Interaction) {
        seat.passengers.toList().forEach { if (it.vehicle === seat) it.leaveVehicle() }
        seat.remove()
    }

    fun canBoard(scene: MineExpeditionScene, state: MineExpeditionState, player: Player): Boolean =
        player.isOnline && player.vehicle == null && onDeck(scene, player.location, localCenter(scene, state))

    fun riding(scene: MineExpeditionScene, player: Player): Boolean =
        runtimes[key(scene)]?.seats?.get(player.uniqueId)?.let { player.vehicle === it } == true

    fun park(scene: MineExpeditionScene) { runtimes[key(scene)]?.let(::park) }

    private fun park(runtime: Runtime) {
        val seats = runtime.seats.values.toList()
        runtime.seats.clear()
        seats.forEach(::removeSeat)
    }

    fun turns(scene:MineExpeditionScene):Map<String,Double> = runtimes[key(scene)]?.crankAngles.orEmpty()

    fun turn(scene: MineExpeditionScene, id: String, radians: Double) {
        runtimes[key(scene)]?.crankAngles?.set(id, radians)
    }

    fun clear(scene: MineExpeditionScene) {
        val key = key(scene)
        runtimes.remove(key)?.let(::remove)
    }

    fun cleanup() {
        runtimes.values.toList().forEach(::remove)
        runtimes.clear()
    }

    private fun runtime(scene: MineExpeditionScene, state: MineExpeditionState, local: ExpeditionPoint): Runtime? {
        val key = key(scene)
        val current = runtimes[key] ?: Runtime(key).also { runtimes[key] = it }
        val roles = displayAnchors(scene, local).keys
        roles.forEach { role ->
            val display = current.displays[role]?.takeIf(Entity::isValid)
                ?: find(scene, local, role) as? BlockDisplay
                ?: spawnDisplay(scene, local, role)
            if (display != null) current.displays[role] = display
        }
        return current
    }

    private fun spawnCarrier(scene: MineExpeditionScene, location: Location): Interaction =
        scene.world.spawn(location.clone().add(0.0, 0.02, 0.0), Interaction::class.java) { seat ->
            mark(seat, "carrier", scene)
            seat.interactionWidth = 0.01f
            seat.interactionHeight = 0.01f
            seat.isResponsive = false
            seat.isInvulnerable = true
            seat.isPersistent = false
        }

    private fun spawnDisplay(scene: MineExpeditionScene, local: ExpeditionPoint, role: String): BlockDisplay? {
        val material = displayMaterial(scene.kind, role) ?: return null
        return scene.world.spawn(scene.at(local), BlockDisplay::class.java) { display ->
            mark(display, role, scene)
            display.block = material.createBlockData()
            display.brightness = MineDisplayLighting.brightness(material)
            display.viewRange = 5f
            display.interpolationDuration = 4
            display.teleportDuration = 4
            display.isPersistent = false
            display.isGlowing = false
            display.glowColorOverride = when (scene.kind) {
                MineExpeditionKind.LAST_DESCENT -> Color.fromRGB(0x48, 0xd5, 0xff)
                MineExpeditionKind.DRILLING_ARK -> Color.fromRGB(0xff, 0xb2, 0x49)
                MineExpeditionKind.DEAD_FACTORY -> Color.fromRGB(0xff, 0x67, 0x32)
            }
            display.transformation = display.transformation.also { transform ->
                transform.scale.set(0.82f, 0.82f, 0.82f)
            }
        }
    }

    private fun positionDisplays(
        scene: MineExpeditionScene,
        runtime: Runtime,
        local: ExpeditionPoint,
        state: MineExpeditionState,
        now: Long,
        cargoClaimed: Boolean,
    ) {
        val phase = (now % ANIMATION_PERIOD).toDouble() / ANIMATION_PERIOD * Math.PI * 2.0
        displayAnchors(scene, local).forEach { (role, anchor) ->
            val display = runtime.displays[role] ?: return@forEach
            if (!display.isValid) return@forEach
            if (scene.kind == MineExpeditionKind.LAST_DESCENT && scene.placement.geometryVersion >= 4 &&
                role.startsWith("lift_chain_")) {
                val bottom = local.y + 2
                val top = scene.plan.stations["lift_top"]?.y?.plus(6) ?: 63
                val length = (top - bottom).coerceAtLeast(1)
                display.teleport(scene.at(ExpeditionPoint(
                    if (role.endsWith("left")) local.x - 3 else local.x + 3,
                    bottom, local.z - 2)))
                display.transformation = display.transformation.also { transform ->
                    transform.translation.set(-.09f, 0f, -.09f)
                    transform.scale.set(.18f, length.toFloat(), .18f)
                }
                return@forEach
            }
            val pivot = scene.at(anchor)
            val activeFactory = state.stage != MineExpeditionStage.FACTORY_WATER
            val crank = runtime.crankAngles["crane_control"] ?: 0.0
            val craneTravel = when (state.stage) {
                MineExpeditionStage.FACTORY_INSTALL, MineExpeditionStage.COMPLETE -> 1.0
                MineExpeditionStage.FACTORY_CRANE -> (crank / (Math.PI * 2)).coerceIn(0.0, 1.0)
                else -> 0.0
            }
            var chainLength = 8f
            if (scene.kind == MineExpeditionKind.DEAD_FACTORY && role in setOf("crane", "core")) {
                val modern = MineFactoryProgram.usesConnectedCrusherLine(scene.plan)
                val source = scene.plan.stations.getValue("pour_control")
                val destination = if ("crane_load" in scene.plan.stations)
                    MineFactoryLine.effectiveStation(scene.plan, "crane_load")
                else scene.plan.stations.getValue("assembly_socket")
                val from = if (modern) furnishingPoint(scene, "pour_control", source) else ExpeditionPoint(12, 5, -6)
                val to = if (modern) furnishingPoint(scene, if ("crane_load" in scene.plan.stations) "crane_load" else "assembly_socket", destination)
                    else ExpeditionPoint(0, 5, -6)
                pivot.x = scene.at(from).x + (to.x - from.x) * craneTravel
                pivot.z = scene.at(from).z + (to.z - from.z) * craneTravel
                var loadY = scene.placement.originY + from.y + 2.2 +
                    (to.y - from.y - .2) * craneTravel + sin(craneTravel * Math.PI) * 4.0
                if (state.stage == MineExpeditionStage.FACTORY_CRANE) runtime.manualCrane?.let { pose ->
                    pivot.x = pose.x; pivot.z = pose.z; loadY = pose.y
                }
                val ceilingY = scene.placement.originY + 17.0
                chainLength = (ceilingY - (loadY + .5)).coerceAtLeast(.1).toFloat()
                pivot.y = if (role == "core") loadY else ceilingY - chainLength / 2
            }
            val pressPhase=(runtime.crankAngles["assembly_socket"] ?: 0.0).coerceAtLeast(0.0)
            val pressing=state.stage==MineExpeditionStage.FACTORY_INSTALL && pressPhase>0
            val modernPressLine=scene.kind==MineExpeditionKind.DEAD_FACTORY &&
                MineFactoryProgram.usesConnectedCrusherLine(scene.plan) && "crane_load" in scene.plan.stations
            val rollerPhase=(runtime.crankAngles["roller_transfer"] ?: 0.0).coerceAtLeast(0.0)
            val rollerTravel=(rollerPhase/(Math.PI*2)).coerceIn(0.0,1.0)
            val poured=if(state.stage==MineExpeditionStage.FACTORY_POUR)
                ((runtime.crankAngles["pour_control"] ?: 0.0)/(Math.PI*2)).coerceIn(0.0,1.0).toFloat() else 0f
            if(scene.kind==MineExpeditionKind.DEAD_FACTORY && role=="core" &&
                state.stage==MineExpeditionStage.FACTORY_INSTALL && (pressing || cargoClaimed || modernPressLine)) {
                if (modernPressLine) {
                    // Once the crane has placed the billet, the conveyor owns
                    // it. Interpolate from its load rack to the press instead
                    // of snapping straight to the press face.
                    val start = furnishingPoint(scene,"crane_load",
                        MineFactoryLine.effectiveStation(scene.plan, "crane_load"))
                    val end = furnishingPoint(scene,"assembly_socket",scene.plan.stations.getValue("assembly_socket"))
                    val from = scene.at(start).add(0.0,1.95,0.0)
                    val to = scene.at(end).add(0.0,1.95,0.0)
                    // The roller transfer owns the billet's trip to the press.
                    // The press stroke angle must never move it before the
                    // rollers have placed it at their far end.
                    val transfer = rollerTravel
                    pivot.x=from.x+(to.x-from.x)*transfer
                    pivot.y=from.y+(to.y-from.y)*transfer
                    pivot.z=from.z+(to.z-from.z)*transfer
                } else if (pressing) {
                    val press=furnishingPoint(scene,"assembly_socket",scene.plan.stations.getValue("assembly_socket"))
                    val at=scene.at(press).add(0.0,1.95,0.0)
                    pivot.x=at.x; pivot.y=at.y; pivot.z=at.z
                }
            }
            if(scene.kind==MineExpeditionKind.DEAD_FACTORY && role=="molten") {
                val bed=furnishingPoint(scene,"pour_control",scene.plan.stations.getValue("pour_control"))
                pivot.y=scene.at(bed).y+1.73+poured*.4
            }
            if (display.location.distanceSquared(pivot) > 0.0001) display.teleport(pivot)
            val rotation = Quaternionf()
            val scale = when {
                role.startsWith("wheel") -> {
                    rotation.rotateZ((if (activeFactory) phase else 0.0).toFloat() + if (role == "wheel_cross") (Math.PI / 2).toFloat() else 0f)
                    Vector3f(10f, 0.4f, 0.6f)
                }
                role.startsWith("drill") -> {
                    rotation.rotateZ(phase.toFloat() * 2 + if (role == "drill_cross") (Math.PI / 2).toFloat() else 0f)
                    Vector3f(3.6f, 0.55f, 0.65f)
                }
                scene.kind == MineExpeditionKind.DEAD_FACTORY && role == "crane" -> Vector3f(0.3f, chainLength, 0.3f)
                scene.kind == MineExpeditionKind.DEAD_FACTORY && role == "core" -> {
                    val modernTransfer = modernPressLine && state.stage == MineExpeditionStage.FACTORY_INSTALL &&
                        (rollerPhase > 0.0 || pressing)
                    val modernPlaced = modernPressLine && state.stage == MineExpeditionStage.FACTORY_INSTALL
                    val visible = state.stage == MineExpeditionStage.FACTORY_CRANE || modernPlaced || modernTransfer ||
                        (state.stage == MineExpeditionStage.FACTORY_INSTALL && !cargoClaimed)
                    if (visible || pressing) Vector3f(1.6f, 1.0f, 1.6f) else Vector3f(0f)
                }
                scene.kind == MineExpeditionKind.DEAD_FACTORY && role == "molten" -> {
                    if(poured>0) Vector3f(3.4f,.1f,2.2f) else Vector3f(0f)
                }
                else -> Vector3f(0.8f)
            }
            val translation = rotation.transform(Vector3f(scale).mul(-0.5f))
            MineDisplayPose.apply(display, Transformation(translation, rotation, scale, Quaternionf()))
        }
    }

    private fun translatedBlueprint(
        scene: MineExpeditionScene,
        previous: ExpeditionPoint?,
        center: ExpeditionPoint,
    ): Map<ExpeditionPoint, String> {
        val body = MineExpeditionMachines.blocks(scene.kind)
        if (body.isEmpty()) return emptyMap()
        val changes = linkedMapOf<ExpeditionPoint, String>()
        if (previous != null && previous != center) body.keys.forEach { relative ->
            val point = previous.offset(relative.x, relative.y, relative.z)
            // Restore the captured terrain recipe below the moving body. Missing
            // sparse cells are natural solid stone by the scene contract.
            changes[point] = scene.plan.blocks[point] ?: "minecraft:stone"
        }
        body.forEach { (relative, block) ->
            changes[center.offset(relative.x, relative.y, relative.z)] = block
        }
        require(changes.size <= 1_024) { "Moving machine projection is too large" }
        return changes
    }

    private fun targetAfter(plan: MineExpeditionPlan, before: MineExpeditionState, after: MineExpeditionState): ExpeditionPoint {
        val route = MineExpeditionMotion.points(plan, before)
        return if (after.stage != before.stage) route.last()
        else route[after.motionStep.coerceIn(0, route.lastIndex)]
    }

    private fun displayAnchors(scene: MineExpeditionScene, center: ExpeditionPoint): Map<String, ExpeditionPoint> = when (scene.kind) {
        MineExpeditionKind.LAST_DESCENT -> linkedMapOf<String, ExpeditionPoint>().apply {
            put("drive", center.offset(0, 2, -2))
            put("frame", center.offset(-2, 1, -2))
            put("core", center.offset(2, 1, -2))
            if (scene.placement.geometryVersion >= 4) {
                put("lift_chain_left", center.offset(-3, 2, -2))
                put("lift_chain_right", center.offset(3, 2, -2))
            }
        }
        MineExpeditionKind.DRILLING_ARK -> if (scene.placement.geometryVersion >= 3) emptyMap() else linkedMapOf(
            "drive" to center.offset(0, 2, -4),
            "boiler" to center.offset(0, 1, -2),
            "lamp" to center.offset(-3, 2, 0),
            "drill" to center.offset(0, 1, 8),
            "drill_cross" to center.offset(0, 1, 8),
        )
        MineExpeditionKind.DEAD_FACTORY -> linkedMapOf(
            "wheel" to ExpeditionPoint(if (MineFactoryProgram.usesConnectedCrusherLine(scene.plan)) -24 else -15, 11, 0),
            "wheel_cross" to ExpeditionPoint(if (MineFactoryProgram.usesConnectedCrusherLine(scene.plan)) -24 else -15, 11, 0),
            "crane" to ExpeditionPoint(0, 16, -6),
            "boiler" to if(MineFactoryProgram.usesConnectedCrusherLine(scene.plan)) furnishingPoint(scene,"decor_furnace_left",ExpeditionPoint(-17,12,-13)) else ExpeditionPoint(14,11,1),
            "molten" to if(MineFactoryProgram.usesConnectedCrusherLine(scene.plan)) furnishingPoint(scene,"pour_control",scene.plan.stations.getValue("pour_control").offset(dy=2)) else ExpeditionPoint(12,6,-6),
            "core" to ExpeditionPoint(0, 6, -6),
        ).filterKeys { !MineFactoryProgram.usesConnectedCrusherLine(scene.plan) || (!it.startsWith("wheel") && it != "boiler") }
    }

    private fun displayMaterial(kind: MineExpeditionKind, role: String): Material? = when (kind) {
        MineExpeditionKind.LAST_DESCENT -> when (role) {
            "drive" -> Material.REDSTONE_BLOCK
            "frame" -> Material.COPPER_BLOCK
            "core" -> Material.SEA_LANTERN
            "lift_chain_left", "lift_chain_right" -> Material.IRON_CHAIN
            else -> null
        }
        MineExpeditionKind.DRILLING_ARK -> when (role) {
            "drive" -> Material.COPPER_BLOCK
            "boiler" -> Material.BLAST_FURNACE
            "lamp" -> Material.LANTERN
            "drill", "drill_cross" -> Material.IRON_BLOCK
            else -> null
        }
        MineExpeditionKind.DEAD_FACTORY -> when (role) {
            "wheel", "wheel_cross" -> Material.DARK_OAK_PLANKS
            "crane" -> Material.IRON_CHAIN
            "boiler" -> Material.COPPER_BLOCK
            "molten" -> Material.MAGMA_BLOCK
            "core" -> Material.IRON_BLOCK
            else -> null
        }
    }

    private fun find(scene: MineExpeditionScene, local: ExpeditionPoint, role: String): Entity? {
        val center = scene.at(local)
        return scene.world.getNearbyEntities(center, SEARCH_RADIUS, SEARCH_RADIUS, SEARCH_RADIUS).firstOrNull { entity ->
            isOwned(entity) && entity.persistentDataContainer.get(roleKey, PersistentDataType.STRING) == role &&
                entity.persistentDataContainer.get(zoneKey, PersistentDataType.STRING) == scene.zoneId &&
                entity.persistentDataContainer.get(sequenceKey, PersistentDataType.LONG) == scene.sequence &&
                entity.persistentDataContainer.get(nonceKey, PersistentDataType.LONG) == scene.objectiveNonce
        }
    }

    private fun mark(entity: Entity, role: String, scene: MineExpeditionScene) {
        entity.persistentDataContainer.apply {
            set(machineKey, PersistentDataType.INTEGER, 1)
            set(roleKey, PersistentDataType.STRING, role)
            set(zoneKey, PersistentDataType.STRING, scene.zoneId)
            set(sequenceKey, PersistentDataType.LONG, scene.sequence)
            set(nonceKey, PersistentDataType.LONG, scene.objectiveNonce)
        }
    }

    private fun isOwned(entity: Entity): Boolean =
        entity.persistentDataContainer.get(machineKey, PersistentDataType.INTEGER) == 1

    private fun remove(runtime: Runtime) {
        runtime.ark?.close()
        park(runtime)
        runtime.displays.values.forEach(Entity::remove)
        runtime.displays.clear()
    }

    private fun key(scene: MineExpeditionScene): SceneKey =
        SceneKey(scene.world.name, scene.zoneId, scene.sequence, scene.objectiveNonce)

    private fun near(player: Location, center: Location, radius: Double): Boolean =
        player.world === center.world && player.distanceSquared(center) <= radius * radius

    private fun onDeck(scene: MineExpeditionScene, player: Location, local: ExpeditionPoint): Boolean {
        val center = scene.at(local)
        val lift = scene.kind == MineExpeditionKind.LAST_DESCENT
        return player.world === scene.world && abs(player.y - center.y) <= 2.5 &&
            abs(player.x - center.x) <= (if (lift) 2.9 else 3.9) && abs(player.z - center.z) <= (if (lift) 2.0 else 5.9)
    }

    private fun isMotion(state: MineExpeditionState, scene: MineExpeditionScene): Boolean =
        state.stage in MOVING_STAGES || (scene.kind == MineExpeditionKind.LAST_DESCENT &&
            state.stage == MineExpeditionStage.DESCENT_ENGINE && MineExpeditionEngine.isModernLastDescent(state))

    private companion object {
        val MOVING_STAGES = setOf(
            MineExpeditionStage.DESCENT_MIDDLE,
            MineExpeditionStage.DESCENT_BOTTOM,
            MineExpeditionStage.ARK_FORK,
            MineExpeditionStage.ARK_CHAMBER,
            MineExpeditionStage.ARK_HOME,
        )
        const val SEARCH_RADIUS = 40.0
        const val ANIMATION_PERIOD = 4_000L
        const val PARTICLE_PERIOD = 350L
    }
}
