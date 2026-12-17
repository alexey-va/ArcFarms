package ru.ruscrafting.farms.paper.lumber.scene

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.block.Block
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PacketDisplayScene
import ru.arc.paper.scene.PaperSpatialControls
import ru.arc.paper.scene.SceneAudience
import ru.arc.paper.scene.SceneDisplayStyle
import ru.arc.paper.scene.SceneFrame
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.scene.ScenePose
import ru.arc.paper.scene.SpatialControl
import ru.arc.paper.scene.SpatialControlController
import ru.arc.paper.scene.SpatialControlFrame
import ru.arc.paper.scene.SpatialHitPlane
import ru.arc.paper.scene.SpatialInputProfile
import ru.arc.paper.scene.SpatialNativeTarget
import ru.arc.paper.scene.SpatialReach
import ru.arc.paper.scene.SpatialSceneKey
import ru.arc.paper.scene.SpatialSceneScope
import ru.ruscrafting.farms.domain.lumber.LumberAction
import ru.ruscrafting.farms.domain.lumber.LumberInput
import ru.ruscrafting.farms.domain.lumber.LumberIncidentType
import ru.ruscrafting.farms.domain.lumber.LumberPhase
import ru.ruscrafting.farms.domain.lumber.LumberPose
import ru.ruscrafting.farms.domain.lumber.LumberVisualView
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetStatus
import ru.ruscrafting.farms.paper.worksite.WorksiteWaterJet
import ru.ruscrafting.farms.paper.lumber.sawmill.CedarSawmillController
import ru.ruscrafting.farms.paper.lumber.sawmill.CedarSawmillDisplays
import ru.ruscrafting.farms.paper.lumber.sawmill.CedarSawmillGeometry
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sign

/** Private packet visuals and interaction proxies. The worksite owns accepted actions. */
internal class PacketLumberPresentation(
    plugin: Plugin,
    private val displays: PaperPacketDisplays,
    private val worldName: String,
    private val permission: String,
    private val warehouse: LumberPose,
    private val interactionRadius: Double,
    private val onUse: (Player) -> Unit,
) : SpatialControlController<Long, LumberInput>(), LumberPresentation {
    private var viewers: Set<UUID> = emptySet()
    private val group = displays.createAudienceGroup { it.hasPermission(permission) && it.world.name == worldName && it.uniqueId in viewers }
    private val audience = SceneAudience.Public(group)
    private val scenes = mutableMapOf<Int, PacketDisplayScene<String>>()
    private val controls = PaperSpatialControls(plugin, displays, this)
    private val logTether = LumberLogTether(plugin)
    private var mill: CedarSawmillController? = null
    private var worldId: UUID? = null
    private var view: LumberVisualView? = null
    private var deliveredAt = 0L
    private var smokeFrame: Long? = null
    private var frame: SpatialControlFrame<Long, LumberInput>? = null
    private var masked: Set<WorksitePosition> = emptySet()
    private val blocks = mutableMapOf<String, org.bukkit.block.data.BlockData>()
    private val items = CedarSawmillDisplays.CUSTOM_MODEL_DATA.keys.associateWith(CedarSawmillDisplays::item)

    override fun render(view: LumberVisualView) {
        val acceptedChop = this.view?.let { previous -> previous.state.roundId == view.state.roundId &&
            view.state.chopHits > previous.state.chopHits && view.chopHitAgeTicks < LumberChopGeometry.HIT_TICKS } == true
        this.view?.let { previous ->
            if (previous.state.phase == LumberPhase.CRANE_TRANSFER && view.state.phase != LumberPhase.CRANE_TRANSFER) {
                deliveredAt = view.now
            }
        }
        this.view = view
        viewers = view.viewers
        val world = Bukkit.getWorld(worldName) ?: return
        if (worldId != world.uid) {
            clearScenes()
            mill?.close()
            mill = CedarSawmillController(world, displays)
            worldId = world.uid
        }
        masked = LumberSceneGeometry.maskedTreeBlocks(view.state).mapTo(hashSetOf()) { it.position }
        mill?.render(view, audience)
        val parts = LumberSceneGeometry.sample(view, warehouse, (view.now - deliveredAt) / 4000.0) + if (view.state.completedRounds > 0)
            LumberSceneGeometry.storedBoards(warehouse) else emptyList()
        val frames = workpieceFrames(world, parts, view)
        for (page in scenes.keys - frames.keys) scenes.remove(page)?.close()
        for ((page, batch) in frames) scenes.getOrPut(page) { PacketDisplayScene(displays) }.apply(batch)
        if (acceptedChop) renderChopDust(view, world)
        renderSmolder(view, world)
        logTether.render(view, view.viewers.mapNotNull(Bukkit::getPlayer).filter(::eligible))
        frame = SpatialControlFrame(view.state.roundId, audience, SpatialSceneScope.World,
            targets(view, parts).flatMap { part -> lumberControls(world, part) },
            // Existing worksite profile accepts owned targets in protected regions;
            // every activation still re-enters the permission check in the controller.
            SpatialInputProfile.ENTITY_BOTH,
            if (view.state.phase == LumberPhase.CHOPPING) SpatialReach.Fixed(interactionRadius) else SpatialReach.NativeInteraction)
        controls.apply(KEY, requireNotNull(frame))
    }

    override fun target(player: Player): LumberInput? {
        if (!eligible(player)) return null
        return controls.target(KEY, player)?.action
    }

    override fun spray(player: Player) {
        if (!eligible(player) || view?.state?.incident?.type != LumberIncidentType.SAWDUST_SMOLDER) return
        val start = player.eyeLocation
        val direction = start.direction.normalize()
        WorksiteWaterJet.renderJet(start.add(direction.clone().multiply(.45)), direction,
            LumberSceneGeometry.HOSE_RANGE, .30, 2, viewers.mapNotNull(Bukkit::getPlayer).filter(::eligible))
    }

    private fun renderChopDust(view: LumberVisualView, world: World) {
        val tree = view.state.tree ?: return
        val material = tree.logs.firstOrNull { it.position == tree.root }?.blockData ?: return
        val half = tree.trunkWidth * .5
        val data = blocks.getOrPut(material) { Bukkit.createBlockData(material) }
        viewers.mapNotNull(Bukkit::getPlayer).filter(::eligible).forEach { viewer ->
            val point = Location(world, tree.root.x + half, tree.root.y + 1.73, tree.root.z + half)
            val eye = viewer.eyeLocation
            val dx = eye.x - point.x
            val dz = eye.z - point.z
            when {
                half == .5 || dx == 0.0 && dz == 0.0 -> point.add(tree.fallX * (half + .02), 0.0, tree.fallZ * (half + .02))
                abs(dx) > abs(dz) -> point.add(sign(dx) * (half + .02), 0.0, dz.coerceIn(-half, half))
                else -> point.add(dx.coerceIn(-half, half), 0.0, sign(dz) * (half + .02))
            }
            viewer.spawnParticle(Particle.BLOCK, point, 5, .12, .09, .12, .04, data)
        }
    }

    private fun renderSmolder(view: LumberVisualView, world: World) {
        if (view.state.incident?.type != LumberIncidentType.SAWDUST_SMOLDER || smokeFrame == view.now / 250) return
        smokeFrame = view.now / 250
        val recipients = viewers.mapNotNull(Bukkit::getPlayer).filter(::eligible)
        val anchors = LumberSceneGeometry.smolderTargets()
        view.state.incident.hotspots?.targets.orEmpty().filter { it.status != ObjectiveTargetStatus.COMPLETED }.forEach { target ->
            val at = anchors.getOrNull(target.id.substringAfterLast('_').toIntOrNull() ?: -1) ?: return@forEach
            val point = Location(world, at.x, at.y, at.z)
            recipients.forEach { viewer ->
                viewer.spawnParticle(Particle.SMALL_FLAME, point, 2, .18, .10, .18, .005)
                viewer.spawnParticle(Particle.SMOKE, point.clone().add(0.0, .22, 0.0), 1, .10, .08, .10, .005)
            }
        }
    }

    override fun current(player: Player, scene: SpatialSceneKey): SpatialControlFrame<Long, LumberInput>? =
        frame?.takeIf { scene == KEY && eligible(player) && it.context == view?.state?.roundId &&
            (view?.state?.phase != LumberPhase.CHOPPING || trunkInReach(player, it.controls)) }

    // The owner re-targets the current frame and rechecks authority before accepting a transition.
    override fun activate(player: Player, scene: SpatialSceneKey, context: Long, action: LumberInput) {
        if (scene == KEY && context == view?.state?.roundId && eligible(player)) onUse(player)
    }

    override fun blocksRay(player: Player, context: Long, block: Block): Boolean =
        WorksitePosition(block.world.name, block.x, block.y, block.z) !in masked

    override fun release(player: Player) {
        viewers = viewers - player.uniqueId
        if (viewers.isEmpty()) hide() else logTether.release(player)
    }

    override fun hide() {
        if (view == null) return
        viewers = emptySet()
        frame = null
        smokeFrame = null
        masked = emptySet()
        controls.clear(KEY)
        logTether.clear()
        clearScenes()
        mill?.close()
        mill = null
        worldId = null
        view = null
    }

    private fun clearScenes() {
        scenes.values.forEach { it.close() }
        scenes.clear()
    }

    override fun cleanup(reason: String) {
        hide()
        controls.close()
        group.close()
        blocks.clear()
    }

    private fun eligible(player: Player): Boolean = player.hasPermission(permission) && player.world.name == worldName &&
        player.uniqueId in viewers && player.isOnline && !player.isDead

    // Keep every tree block in the same frame when notch pieces appear or lower leaves drop.
    // Cut details, chips and other props have their own frame with the same audience.
    internal fun workpieceFrames(world: World, parts: List<LumberSceneGeometry.Part>, view: LumberVisualView) =
        parts.groupBy { it.treeBlockIndex?.div(MAX_FRAME_PARTS) ?: -1 }.mapValues { (_, batch) ->
            SceneFrame(batch.map { rendered(world, it, view) }, audience, 0)
        }

    private fun rendered(world: World, part: LumberSceneGeometry.Part, view: LumberVisualView): ScenePart<String> {
        // A stable per-round anchor makes falling/hauling movement use transform interpolation.
        val root = view.state.tree?.root?.takeUnless { view.state.phase.inYard }
        val anchor = Location(world, root?.x?.toDouble() ?: 188.5, root?.y?.toDouble() ?: 73.0, root?.z?.toDouble() ?: 182.2)
        val translation = Vector3f(part.center).sub(anchor.x.toFloat(), anchor.y.toFloat(), anchor.z.toFloat())
        if (part.itemModel == null) translation.add(part.rotation.transform(Vector3f(part.size).mul(-.5f)))
        val pose = ScenePose(anchor, Transformation(translation, Quaternionf(part.rotation), Vector3f(part.size), Quaternionf()))
        val glowing = part.action != null || part.highlight
        val style = if (glowing) GLOWING_STYLE else STYLE
        return if (part.itemModel != null) ScenePart.Item(part.id, pose, style, items.getValue(part.itemModel), ItemDisplay.ItemDisplayTransform.NONE, part.visible)
        else ScenePart.Block(part.id, pose, style, blocks.getOrPut(requireNotNull(part.block)) { Bukkit.createBlockData(part.block) }, part.visible)
    }

    private fun targets(view: LumberVisualView, parts: List<LumberSceneGeometry.Part>): List<LumberSceneGeometry.Part> = buildList {
        val state = view.state
        if (state.incident != null) {
            addAll(parts.filter { it.action != null }.map { part ->
                if (part.action?.action == LumberAction.EXTINGUISH_SAWDUST)
                    part.copy(center = Vector3f(part.center).add(0f, .26f, 0f), size = Vector3f(.95f, .7f, .95f))
                else part.copy(size = Vector3f(.65f, .6f, .65f))
            })
            return@buildList
        }
        fun box(id: String, at: LumberPose, size: Vector3f, action: LumberAction) {
            add(LumberSceneGeometry.Part(id, LumberSceneGeometry.vector(at), size,
                Quaternionf().rotationY(Math.toRadians(-at.yaw.toDouble()).toFloat()), action = LumberInput(action)))
        }
        when (state.phase) {
            LumberPhase.MARKING_STACK, LumberPhase.SIGNALING_CRANE -> addAll(parts.filter { it.action != null })
            LumberPhase.CHOPPING -> state.tree?.let { addAll(LumberChopGeometry.targets(it)) }
            LumberPhase.DELIMBING -> addAll(parts.filter { it.action?.action == LumberAction.CUT_BRANCH })
            LumberPhase.LOADING_CART -> state.tree?.let {
                add(LumberSceneGeometry.pickupTarget(LumberSceneGeometry.felledStock(it), LumberAction.LOAD_CART))
            }
            LumberPhase.HAULING -> {
                if (state.cartCarrier == null) state.cart?.let {
                    add(LumberSceneGeometry.pickupTarget(LumberSceneGeometry.draggedStock(it), LumberAction.TAKE_CART))
                }
                if (state.cartCarrier != null) box("receiving-zone", LumberSceneGeometry.receivingCenter().copy(y = LumberSceneGeometry.receivingCenter().y + .75),
                    Vector3f(6f, 1.5f, 6f), LumberAction.LOAD_SAWMILL)
            }
            LumberPhase.SAWING -> if (!state.sawRunning) {
                val controlIds = CedarSawmillGeometry.parts.filter { it.control }.mapTo(hashSetOf()) { it.id }
                CedarSawmillController.frame(view).poses.filter { it.partId in controlIds }.forEach { pose ->
                    add(LumberSceneGeometry.Part(pose.partId, Vector3f(pose.center).add(CedarSawmillGeometry.origin), pose.size, pose.rotation,
                        action = LumberInput(LumberAction.SAW_LEVER)))
                }
            }
            else -> Unit
        }
    }

    private companion object {
        const val MAX_FRAME_PARTS = 256 // Arc Core SceneFrame limit
        val KEY = SpatialSceneKey("cedar-lumber-workpiece")
        val STYLE = SceneDisplayStyle(Display.Billboard.FIXED, Display.Brightness(12, 12), 0, 2, 1.25f, 0f, 0f, 0f, 0f, false, null)
        val GLOWING_STYLE = STYLE.copy(glowing = true, glowColor = Color.fromRGB(0xffc857))
    }
}

/** A masked log still has block reach on air gestures. Core checks the configured cap and occlusion. */
internal fun trunkInReach(player: Player, controls: List<SpatialControl<LumberInput>>): Boolean {
    val reach = player.getAttribute(Attribute.BLOCK_INTERACTION_RANGE)?.value ?: 4.5
    if (!reach.isFinite() || reach <= 0.0) return false
    val eye = player.eyeLocation
    return controls.any { control ->
        val target = control.nativeTarget ?: return@any false
        val half = target.width * .5
        val h = target.height * .5
        val bounds = BoundingBox.of(target.location().add(0.0, h, 0.0), half, h, half)
        bounds.rayTrace(eye.toVector(), eye.direction, reach) != null
    }
}

/** Six small client targets cover the log without a single oversized square interaction. */
internal fun lumberControls(world: World, part: LumberSceneGeometry.Part): List<SpatialControl<LumberInput>> {
    val action = requireNotNull(part.action)
    val planes = lumberHitPlanes(world, part)
    if (action.action in setOf(LumberAction.CUT_BRANCH, LumberAction.LOAD_SAWMILL))
        return listOf(SpatialControl(part.id, action, planes, null))
    val count = if (part.id == "pickup-log") 6 else 1
    return (0 until count).map { index ->
        val size = Vector3f(part.size.x, part.size.y, part.size.z / count)
        val center = Vector3f(0f, 0f, -part.size.z / 2 + size.z * (index + .5f)).rotate(part.rotation).add(part.center)
        val corners = (0..7).map { bits -> Vector3f(
            if (bits and 1 == 0) -size.x / 2 else size.x / 2,
            if (bits and 2 == 0) -size.y / 2 else size.y / 2,
            if (bits and 4 == 0) -size.z / 2 else size.z / 2).rotate(part.rotation).add(center) }
        val width = maxOf(corners.maxOf { it.x } - corners.minOf { it.x }, corners.maxOf { it.z } - corners.minOf { it.z })
        val bottom = corners.minOf { it.y }
        val target = SpatialNativeTarget(Location(world, center.x.toDouble(), bottom.toDouble(), center.z.toDouble()),
            width, corners.maxOf { it.y } - bottom)
        SpatialControl("${part.id}-$index", action, planes, target)
    }
}

/** Full cuboid faces used by both qualified input and its endpoint/side ray regression. */
internal fun lumberHitPlanes(world: World, part: LumberSceneGeometry.Part): List<SpatialHitPlane> {
    val basis = listOf(Vector3f(1f, 0f, 0f), Vector3f(0f, 1f, 0f), Vector3f(0f, 0f, 1f)).map { part.rotation.transform(it) }
    val sizes = listOf(part.size.x, part.size.y, part.size.z)
    return (0..2).flatMap { axis ->
        val right = if (axis == 0) 2 else 0
        val up = if (axis == 1) 2 else 1
        listOf(-1f, 1f).map { side ->
            val point = Vector3f(basis[axis]).mul(side * sizes[axis] / 2).add(part.center)
            SpatialHitPlane(Location(world, point.x.toDouble(), point.y.toDouble(), point.z.toDouble()),
                basis[right].vector(), basis[up].vector(), sizes[right].toDouble(), sizes[up].toDouble(), false)
        }
    }
}

private fun Vector3f.vector() = Vector(x.toDouble(), y.toDouble(), z.toDouble())
