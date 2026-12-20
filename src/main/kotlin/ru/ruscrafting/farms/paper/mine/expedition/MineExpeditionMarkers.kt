package ru.ruscrafting.farms.paper.mine.expedition

import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.*
import ru.ruscrafting.farms.paper.worksite.quaternionDot

/** Large readable controls; only their click hitboxes are server entities. */
internal class MineExpeditionMarkers(
    private val plugin: Plugin,
    keyName: String = "mine_expedition_control",
    private var renderer: PaperPacketDisplays? = null,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    data class Target(val id: String, val location: Location, val material: Material, val label: Component,
        val block: Boolean = false, val model: String? = null, val modelScale: Float = 1f, val glowing: Boolean = true,
        val yaw: Int = 0, val editKey: String? = null,
        val editBase: ru.ruscrafting.farms.domain.mine.expedition.ExpeditionPoint? = null,
        val interactive: Boolean = true)
    private data class Marker(val displays: List<PacketBlockDisplay>, val hitbox: Interaction,
        val label: PacketTextDisplay, var target: Target, var parts: List<MineDisplayBlueprints.Part>,
        var phase: Float = 0f, var signal: Material = Material.AIR,
        var offset: Vector = Vector(),
        val hiddenMotionUntil: MutableMap<String, Long> = mutableMapOf())
    private val key = NamespacedKey(plugin, keyName)
    private val markers = linkedMapOf<String, Marker>()
    private fun renderer() = renderer ?: PaperPacketDisplays(plugin, "mine-expedition-markers").also { renderer = it }

    fun identity(entity: Entity): String? = entity.persistentDataContainer.get(key, PersistentDataType.STRING)
    /** Returns an identity only when this marker owner still owns the live hitbox. */
    fun ownedIdentity(entity: Entity): String? = identity(entity)?.takeIf { id ->
        markers[id]?.hitbox?.uniqueId == entity.uniqueId
    }
    fun editable(entity: Entity): Target? = identity(entity)?.let { markers[it]?.target }?.takeIf { it.editKey != null }
    private fun entrance(t: Target) = t.id == "enter" || t.id.startsWith("enter_")
    private fun portal(t: Target) = entrance(t) || t.id.startsWith("return_")
    private fun portalParts(target: Target) =
        MineExpeditionPortalModel.parts(returning = !entrance(target), ready = target.glowing)

    fun reconcile(scope: String, targets: List<Target>) {
        val expected = targets.mapTo(hashSetOf()) { "$scope/${it.id}" }
        markers.keys.filter { it.startsWith("$scope/") && it !in expected }.forEach(::remove)
        val deadline = nanoTime() + 2_000_000L
        var spawned = 0
        for (target in targets) {
            val id = "$scope/${target.id}"
            val old = markers[id]
            if (old == null || !old.hitbox.isValid || old.target.material != target.material ||
                old.target.interactive != target.interactive || old.target.block != target.block || old.target.model != target.model || old.target.modelScale != target.modelScale || old.target.yaw != target.yaw || old.target.location != target.location) {
                if (spawned >= 2 || nanoTime() > deadline) continue
                remove(id)
                markers[id] = spawn(id, target)
                spawned++
            } else {
                if (old.target.label != target.label) old.label.text(target.label)
                if (old.target.glowing != target.glowing) {
                    val parts = if (portal(target)) portalParts(target) else old.parts
                    old.displays.forEachIndexed { index, display ->
                        if (parts !== old.parts && parts[index].material != old.parts[index].material) {
                            val material = parts[index].material
                            display.blockData = material.createBlockData()
                            display.brightness = MineDisplayLighting.brightness(material, MineExpeditionPortalModel.illuminated(material))
                        }
                        display.isGlowing = glowFor(target, parts, index)
                    }
                    old.parts = parts
                }
                old.target = target
            }
        }
    }

    fun nearest(location: Location, scope: String): Target? = markers.entries.asSequence()
        .filter { it.key.startsWith("$scope/") && it.value.target.location.world === location.world }
        .map { it.value.target }.filter { it.location.distanceSquared(location) <= 9.0 }
        .minByOrNull { it.location.distanceSquared(location) }

    /** World position of the moving marker, including its current local translation. */
    fun displayedAt(scope: String, id: String): Location? =
        markers["$scope/$id"]?.let { it.target.location.clone().add(it.offset) }

    fun at(scope:String,id:String,x:Double=0.0,y:Double=0.0,z:Double=0.0):Location? {
        val target=markers["$scope/$id"]?.target ?: return null
        val offset=Quaternionf().rotateY(Math.toRadians(target.yaw.toDouble()).toFloat())
            .transform(Vector3f(x.toFloat(),y.toFloat(),z.toFloat()).mul(target.modelScale))
        return target.location.clone().add(offset.x.toDouble(),offset.y.toDouble(),offset.z.toDouble())
    }

    /** Only retained, rendered engines participate; editor transforms and current animation are authoritative. */
    fun inspectEngine(player: org.bukkit.entity.Player, maxDistance: Double = 8.0): MineDisplayInspection.Hit? {
        val eye = player.eyeLocation
        val block = player.rayTraceBlocks(maxDistance, org.bukkit.FluidCollisionMode.NEVER)
        var closest = block?.hitPosition?.distance(eye.toVector())?.coerceAtMost(maxDistance) ?: maxDistance
        var selected: MineDisplayInspection.Hit? = null
        for (marker in markers.values) {
            val target = marker.target
            if (target.model != MineDieselGeneratorModel.kind || target.location.world !== eye.world ||
                target.location.distanceSquared(eye) > 400.0 || target.modelScale <= 0f) continue
            val inverse = Quaternionf().rotateY(-Math.toRadians(target.yaw.toDouble()).toFloat())
            val origin = eye.toVector().subtract(target.location.toVector()).subtract(marker.offset)
            val localEye = inverse.transform(Vector3f(origin.x.toFloat(), origin.y.toFloat(), origin.z.toFloat()))
                .div(target.modelScale)
            val heading = eye.direction
            val localRay = inverse.transform(Vector3f(heading.x.toFloat(), heading.y.toFloat(), heading.z.toFloat()))
            val hit = MineDisplayInspection.pick(marker.parts, marker.phase, localEye, localRay,
                (closest / target.modelScale).toFloat()) ?: continue
            closest = hit.distance * target.modelScale.toDouble()
            selected = hit
        }
        return selected
    }

    fun clear(scope: String) = markers.keys.filter { it.startsWith("$scope/") }.forEach(::remove)
    fun retainSites(ids: Set<Long>) {
        markers.keys.filter { key ->
            (key.startsWith("exit:") || key.startsWith("furnish:") || key.startsWith("result:")) &&
                key.substringBefore('/').substringAfter(':').toLongOrNull() !in ids
        }.forEach(::remove)
    }
    fun cleanup() { markers.keys.toList().forEach(::remove); renderer?.close(); renderer = null }
    fun onChunkLoad(chunk: org.bukkit.Chunk) {
        val owned = markers.values.mapTo(hashSetOf()) { it.hitbox.uniqueId }
        chunk.entities.filter { identity(it) != null && it.uniqueId !in owned }.forEach(Entity::remove)
    }

    fun rotate(scope: String, id: String, radians: Double) {
        val marker = markers["$scope/$id"] ?: return
        if (portal(marker.target) || marker.target.block) return
        if (marker.parts.isEmpty()) return
        marker.phase = radians.toFloat()
        positionParts(marker.displays,marker.parts,marker.target.yaw,marker.phase,marker.target.modelScale)
    }

    /** Move a small control and its exact hitbox without reconciling a new entity each frame. */
    fun translate(scope: String, id: String, localOffset: Vector) {
        val marker = markers["$scope/$id"] ?: return
        if (portal(marker.target) || marker.target.block ||
            !localOffset.x.isFinite() || !localOffset.y.isFinite() || !localOffset.z.isFinite()) return
        val world = Quaternionf().rotateY(Math.toRadians(marker.target.yaw.toDouble()).toFloat())
            .transform(Vector3f(localOffset.x.toFloat(), localOffset.y.toFloat(), localOffset.z.toFloat()))
        val next = Vector(world.x.toDouble(), world.y.toDouble(), world.z.toDouble())
        if (marker.offset.distanceSquared(next) < .000001) return
        val delta = next.clone().subtract(marker.offset)
        val at = marker.target.location.clone().add(next)
        marker.displays.forEach { it.teleport(at) }
        marker.hitbox.teleport(marker.hitbox.location.clone().add(delta))
        marker.label.teleport(marker.label.location.clone().add(delta))
        marker.offset = next
    }

    /** Toggle one transient assembly motion without respawning the marker. */
    fun motionVisible(scope: String, id: String, motion: String, visible: Boolean) {
        val marker = markers["$scope/$id"] ?: return
        val matching = marker.parts.withIndex().filter { it.value.motion == motion }
        if (matching.isEmpty()) return
        if (matching.all { marker.displays[it.index].isVisibleByDefault == visible }) return
        matching.forEach { marker.displays[it.index].interpolationDuration = 0 }
        matching.forEach { marker.displays[it.index].isVisibleByDefault = visible }
        positionParts(marker.displays, marker.parts, marker.target.yaw, marker.phase, marker.target.modelScale, motion=motion)
        if (visible) matching.forEach { marker.displays[it.index].interpolationDuration = DISPLAY_INTERPOLATION_TICKS }
    }

    /** Reposition a hidden moving part without exposing an endpoint-to-start jump. */
    fun repositionMotion(scope: String, id: String, motion: String) {
        val marker = markers["$scope/$id"] ?: return
        val matching = marker.parts.withIndex().filter { it.value.motion == motion }
        if (matching.isEmpty()) return
        matching.forEach { marker.displays[it.index].interpolationDuration = 0 }
        positionParts(marker.displays, marker.parts, marker.target.yaw, marker.phase, marker.target.modelScale, motion=motion)
    }

    /**
     * Hide only the cargo pieces whose own phase crossed the one-way loop
     * boundary.  Cargo pieces are intentionally phase-offset along the deck;
     * a single global reset would make some pieces visibly jump back early.
     */
    fun motionLoopBoundary(scope: String, id: String, motion: String,
        previousPhase: Double, currentPhase: Double, now: Long, hiddenMillis: Long) {
        val marker = markers["$scope/$id"] ?: return
        if (!previousPhase.isFinite() || !currentPhase.isFinite()) return
        val matching = marker.parts.withIndex().filter { it.value.motion == motion }
        if (matching.isEmpty()) return
        val wrapped = mutableListOf<Int>()
        matching.forEach { (index, part) ->
            val previous = normalizedPhase(previousPhase + part.angle)
            val current = normalizedPhase(currentPhase + part.angle)
            val key = "$motion/$index"
            if (current < previous) {
                val display = marker.displays[index]
                display.interpolationDuration = 0
                display.isVisibleByDefault = false
                marker.hiddenMotionUntil[key] = now + hiddenMillis
                wrapped += index
            } else if (marker.hiddenMotionUntil[key]?.let { now >= it } == true) {
                marker.displays[index].interpolationDuration = DISPLAY_INTERPOLATION_TICKS
                marker.displays[index].isVisibleByDefault = true
                marker.hiddenMotionUntil.remove(key)
            }
        }
        if (wrapped.isNotEmpty()) {
            positionParts(marker.displays, marker.parts, marker.target.yaw, currentPhase.toFloat(),
                marker.target.modelScale, motion=motion)
        }
    }

    /** Show a ten-segment furnace thermometer from the transient heat state. */
    fun thermometer(scope: String, id: String, temperature: Double) {
        val marker = markers["$scope/$id"] ?: return
        val matching = marker.parts.withIndex().filter { it.value.motion == "thermometer" }
        if (matching.isEmpty()) return
        val visible = kotlin.math.floor((temperature.coerceIn(0.0, 100.0) / 100.0) * matching.size).toInt()
        matching.forEachIndexed { index, indexed ->
            marker.displays[indexed.index].isVisibleByDefault = index < visible
            marker.displays[indexed.index].interpolationDuration = 0
        }
    }

    fun signal(scope: String, id: String, lit: Material) {
        val marker = markers["$scope/$id"] ?: return
        if (marker.signal == lit) return
        marker.signal = lit
        marker.parts.forEachIndexed { index, part ->
            if (part.motion == "signal" || (part.center.y >= 3.3f && part.material in setOf(Material.LIME_CONCRETE, Material.YELLOW_CONCRETE, Material.RED_CONCRETE))) {
                val material = if (part.motion == "signal" || part.material == lit) lit else Material.GRAY_CONCRETE
                marker.displays[index].blockData = material.createBlockData()
                marker.displays[index].brightness = MineDisplayLighting.brightness(material, material != Material.GRAY_CONCRETE)
            }
        }
        val color = if (lit == Material.LIME_CONCRETE) Color.fromRGB(85, 217, 139) else Color.fromRGB(255, 187, 77)
        marker.displays.forEach { it.glowColorOverride = color }
    }

    private fun positionParts(displays: List<PacketBlockDisplay>, parts: List<MineDisplayBlueprints.Part>, yaw: Int,
        phase: Float, scale: Float, initial: Boolean = false, motion: String? = null) {
        val worldRotation=Quaternionf().rotateY(Math.toRadians(yaw.toDouble()).toFloat())
        displays.zip(parts).forEach { (display,part) ->
            if(!initial && !part.moving) return@forEach
            if(motion != null && part.motion != motion) return@forEach
            val rotation=Quaternionf(worldRotation).mul(MineDisplayBlueprints.rotation(part,phase))
            // Only already visible parts have a previous pose to interpolate from.
            val previous = if (initial) null else display.transformation
            val continuousRotation = previous?.let { MineExpeditionMarkerGeometry.continuousRotation(rotation, it.leftRotation) } ?: rotation
            val center=worldRotation.transform(MineDisplayBlueprints.center(part,phase).mul(scale))
            val corner=Vector3f(part.size).mul(-.5f*scale)
            continuousRotation.transform(corner).add(center)
            val desired=Transformation(corner,continuousRotation,Vector3f(part.size).mul(scale),Quaternionf())
            if (previous != desired) {
                display.interpolationDelay=0
                display.transformation=desired
            }
        }
    }

    private fun normalizedPhase(value: Double): Double {
        val turn = Math.PI * 2.0
        return ((value % turn) + turn) % turn
    }

    private fun spawn(id: String, target: Target): Marker {
        val visuals = mutableListOf<PacketBlockDisplay>()
        val isPortal = portal(target)
        val blueprint = if (isPortal) portalParts(target) else target.model?.let(MineDisplayBlueprints::model).orEmpty()
        fun part(material: Material, x: Float, y: Float, z: Float, sx: Float, sy: Float, sz: Float, glow: Boolean = target.glowing): PacketBlockDisplay {
            return renderer().spawnBlock(target.location, material.createBlockData()).apply {
                if (blueprint.isEmpty()) {
                    transformation = Transformation(Vector3f(x,y,z), Quaternionf(), Vector3f(sx,sy,sz), Quaternionf())
                }
                brightness = MineDisplayLighting.brightness(material, isPortal && MineExpeditionPortalModel.illuminated(material))
                viewRange = 3f
                isGlowing = glow
                glowColorOverride = if (entrance(target)) Color.fromRGB(104, 238, 234) else Color.fromRGB(255, 187, 77)
                interpolationDuration = DISPLAY_INTERPOLATION_TICKS
            }.also { visuals += it }
        }
        when {
            blueprint.isNotEmpty() -> {
                blueprint.forEachIndexed { index, it ->
                    part(it.material,0f,0f,0f,1f,1f,1f,glowFor(target, blueprint, index)).apply {
                        isVisibleByDefault = !it.idleHidden
                        // Discrete hand-operated clicks get a quarter-second turn; continuous
                        // factory drives retain the one-tick pose cadence.
                        if(it.motion=="lever" || target.model in setOf("valve","pipe_valve")) interpolationDuration=5
                    }
                }
                positionParts(visuals, blueprint, target.yaw, 0f, target.modelScale, initial = true)
            }
            target.material == Material.AIR -> Unit // Hitbox and caption over an existing physical furnishing.
            target.block -> part(target.material,-.505f,-.005f,-.505f,1.01f,1.01f,1.01f)
            else -> {
                val material = if (target.material.isBlock) target.material else when(target.material) {
                    Material.COAL -> Material.COAL_BLOCK
                    Material.RAW_IRON -> Material.RAW_IRON_BLOCK
                    Material.IRON_INGOT -> Material.IRON_BLOCK
                    else -> Material.COPPER_BLOCK
                }
                part(material,-.5f,.1f,-.5f,1f,.8f,1f)
                if (target.id.contains("valve") || target.id.contains("weight") || target.id.contains("control")) {
                    part(Material.EXPOSED_COPPER,-.8f,1f,-.09f,1.6f,.18f,.18f)
                    part(Material.EXPOSED_COPPER,-.09f,1f,-.8f,.18f,.18f,1.6f)
                }
            }
        }
        val hitboxBounds = if (!isPortal && blueprint.isNotEmpty())
            MineExpeditionMarkerGeometry.hitbox(blueprint, target.yaw, target.modelScale)
        else null
        val clickAt = target.location.clone().add(
            hitboxBounds?.center?.x?.toDouble() ?: 0.0,
            hitboxBounds?.let { it.center.y-it.height/2f }?.toDouble() ?: 0.0,
            hitboxBounds?.center?.z?.toDouble() ?: 0.0,
        )
        val hitbox = target.location.world.spawn(clickAt, Interaction::class.java) {
            it.interactionWidth = when {
                !target.interactive -> 0f
                isPortal -> MineExpeditionPortalModel.WIDTH
                hitboxBounds != null -> hitboxBounds.width
                else -> 1.8f
            }
            it.interactionHeight = when {
                !target.interactive -> 0f
                isPortal -> MineExpeditionPortalModel.HEIGHT
                hitboxBounds != null -> hitboxBounds.height
                else -> 2f
            }
            it.isResponsive = true; it.isPersistent = false
            it.persistentDataContainer.set(key, PersistentDataType.STRING, id)
        }
        val labelHeight = when {
            isPortal -> MineExpeditionPortalModel.HEIGHT + .25
            target.model in setOf("finished_gear","return_miner", "factory_product_plate", "factory_product_rod") -> 2.1
            target.model in setOf("crane_console", "furnace_console", "furnace_air_console", "machine_console", "mounted_console") -> 2.3
            target.model?.startsWith("factory_") == true && (target.id.startsWith("fx_") || target.id.startsWith("factory_experiment_") || target.model.startsWith("factory_crane_")) ->
                (blueprint.maxOfOrNull { it.center.y + it.size.y / 2 } ?: 1f) * target.modelScale + .5
            target.model?.startsWith("rail_drive_") == true ->
                (blueprint.maxOfOrNull { it.center.y + it.size.y / 2 } ?: 1f) * target.modelScale + .45
            blueprint.isNotEmpty() -> 4.0*target.modelScale
            else -> 2.0
        }
        val buttonCaption = target.model in setOf("factory_crane_button_lift", "factory_crane_button_lower")
        val labelAt = if (buttonCaption) {
            val offset = Quaternionf().rotateY(Math.toRadians(target.yaw.toDouble()).toFloat())
                .transform(Vector3f(0f, -.55f, .215f))
            target.location.clone().add(offset.x.toDouble(), offset.y.toDouble(), offset.z.toDouble()).apply { yaw = target.yaw.toFloat() }
        } else target.location.clone().add(0.0, labelHeight, 0.0)
        val label = renderer().spawnText(labelAt, target.label).apply {
            billboard = if (buttonCaption) Display.Billboard.FIXED else Display.Billboard.CENTER
            brightness = Display.Brightness(15,15); viewRange = .65f
            backgroundColor = Color.fromARGB(if (isPortal) 185 else 100, 12, 18, 24)
            isShadowed = true; isSeeThrough = !buttonCaption
            lineWidth = 180
            transformation = Transformation(Vector3f(), Quaternionf(), Vector3f(if (buttonCaption) .6f else .75f), Quaternionf())
        }
        return Marker(visuals,hitbox,label,target,blueprint)
    }

    private fun remove(id: String) {
        val marker = markers.remove(id) ?: return
        marker.displays.forEach { it.remove() }; marker.hitbox.remove(); marker.label.remove()
    }

    private companion object {
        // MineModule is updated by the shared one-tick visual lane.
        const val DISPLAY_INTERPOLATION_TICKS = 1
    }

    private fun glowFor(target: Target, parts: List<MineDisplayBlueprints.Part>, index: Int): Boolean {
        if (portal(target)) return target.glowing && parts[index].material == Material.NETHER_PORTAL
        return target.glowing && MineExpeditionMarkerGeometry.glows(parts, index)
    }
}

internal data class MineExpeditionMarkerHitbox(val center: Vector3f, val width: Float, val height: Float)

/** Geometry owned by the packet marker, kept pure so click regressions stay cheap to test. */
internal object MineExpeditionMarkerGeometry {
    private val ACTIONABLE_MOTIONS = setOf("rotate", "counter_rotate", "lever")
    private const val MIN_WIDTH = .8f
    private const val MIN_HEIGHT = .8f
    private const val ACTION_PADDING = .16f

    fun actionable(part: MineDisplayBlueprints.Part): Boolean =
        part.moving && part.motion in ACTIONABLE_MOTIONS

    fun glows(parts: List<MineDisplayBlueprints.Part>, index: Int): Boolean {
        val part = parts.getOrNull(index)
        return part == null || !parts.any(::actionable) || actionable(part)
    }

    fun hitbox(parts: List<MineDisplayBlueprints.Part>, yaw: Int, scale: Float): MineExpeditionMarkerHitbox? {
        if (parts.isEmpty()) return null
        val actionable = parts.filter(::actionable)
        val relevant = actionable.ifEmpty { parts }
        val worldRotation = Quaternionf().rotateY(Math.toRadians(yaw.toDouble()).toFloat())
        val points = relevant.flatMap { part ->
            corners(part).map { local -> worldRotation.transform(local.mul(scale)) }
        }
        if (points.isEmpty()) return null
        val minX = points.minOf { it.x }; val maxX = points.maxOf { it.x }
        val minY = points.minOf { it.y }; val maxY = points.maxOf { it.y }
        val minZ = points.minOf { it.z }; val maxZ = points.maxOf { it.z }
        val padding = if (actionable.isNotEmpty()) ACTION_PADDING else 0f
        return MineExpeditionMarkerHitbox(
            center = Vector3f((minX + maxX) / 2f, (minY + maxY) / 2f, (minZ + maxZ) / 2f),
            width = maxOf(maxX - minX, maxZ - minZ).plus(padding * 2f).coerceAtLeast(MIN_WIDTH),
            height = (maxY - minY).plus(padding * 2f).coerceAtLeast(MIN_HEIGHT),
        )
    }

    /** Choose the quaternion sign closest to the last packet pose at a full turn. */
    fun continuousRotation(next: Quaternionf, previous: Quaternionf): Quaternionf =
        if (quaternionDot(next, previous) >= 0f) next else next.set(-next.x, -next.y, -next.z, -next.w)

    private fun corners(part: MineDisplayBlueprints.Part): List<Vector3f> {
        val rotation = MineDisplayBlueprints.rotation(part, 0f)
        val center = MineDisplayBlueprints.center(part, 0f)
        return buildList {
            for (x in listOf(-.5f, .5f)) for (y in listOf(-.5f, .5f)) for (z in listOf(-.5f, .5f)) {
                add(rotation.transform(Vector3f(part.size.x * x, part.size.y * y, part.size.z * z)).add(center))
            }
        }
    }
}
