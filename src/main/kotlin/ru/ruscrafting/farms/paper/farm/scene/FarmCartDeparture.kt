package ru.ruscrafting.farms.paper.farm.scene

import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Barrel
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.paper.ActivityRegion
import ru.ruscrafting.farms.paper.FarmContractSceneSpec
import kotlin.math.abs
import kotlin.math.floor

internal fun interface FarmCartFloor {
    fun clear(block: Block, wheelTrack: Boolean): Boolean
}

/** Collision boxes are block-local. Reject partial treads, steps and protruding fences. */
internal object PaperFarmCartFloor : FarmCartFloor {
    override fun clear(block: Block, wheelTrack: Boolean): Boolean {
        val shape = block.collisionShape.boundingBoxes
        return shape.none { it.maxY > 1.0 } && (!wheelTrack || shape.any {
            it.minX <= 0.0 && it.maxX >= 1.0 && it.minZ <= 0.0 && it.maxZ >= 1.0 && it.maxY == 1.0
        })
    }
}

internal class FarmCartPath private constructor(
    private val region: ActivityRegion,
    private val contact: FarmCartFloor,
    val origin: Location,
    val direction: BlockFace,
    val distance: Double,
) {
    private val dx = direction.modX
    private val dz = direction.modZ

    fun at(advance: Double): Location = origin.clone().add(dx * advance, 0.0, dz * advance)

    /** Check the swept body and both tyre tracks, including any skipped frames. No chunk access before isChunkLoaded. */
    fun clear(from: Double, to: Double): Boolean {
        val world = region.world
        if (!world.isChunkLoaded(origin.blockX shr 4, origin.blockZ shr 4)) return false
        val y = origin.blockY
        val a = at(from - FarmCartDepartureModel.REAR)
        val b = at(to + FarmCartDepartureModel.FRONT)
        val widthX = abs(dz) * FarmCartDepartureModel.HALF_WIDTH
        val widthZ = abs(dx) * FarmCartDepartureModel.HALF_WIDTH
        val xs = floor(minOf(a.x, b.x) - widthX).toInt()..floor(maxOf(a.x, b.x) + widthX).toInt()
        val zs = floor(minOf(a.z, b.z) - widthZ).toInt()..floor(maxOf(a.z, b.z) + widthZ).toInt()
        for (x in xs) for (z in zs) {
            if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
            val foot = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
            if (!region.contains(foot) || !region.contains(foot.add(0.0, 1.0, 0.0))) return false
            if (!world.getBlockAt(x, y, z).type.isAir || !world.getBlockAt(x, y + 1, z).type.isAir) return false
            val along = (x + .5 - origin.x) * dx + (z + .5 - origin.z) * dz
            val pad = FarmCartDepartureModel.CONTACT + .5
            if (!contact.clear(world.getBlockAt(x, y - 1, z), along in (from - pad)..(to + pad))) return false
        }
        return true
    }

    companion object {
        private val directions = listOf(BlockFace.SOUTH, BlockFace.WEST, BlockFace.NORTH, BlockFace.EAST)

        /** Prefer the longest clear lane, breaking ties by the yard's configured heading. */
        fun plan(region: ActivityRegion, at: Location, contact: FarmCartFloor): FarmCartPath? {
            if (!region.contains(at) || at.blockY !in (region.world.minHeight + 1) until region.world.maxHeight - 1) return null
            val facing = at.direction
            val choices = directions.sortedByDescending { it.direction.dot(facing) }
            for (length in listOf(4.5, 3.25, 2.25, 1.5)) for (face in choices) {
                val base = Location(region.world, at.x, at.blockY.toDouble(), at.z).setDirection(face.direction)
                val route = FarmCartPath(region, contact, base, face, length)
                if (route.clear(0.0, length)) return route
            }
            return null
        }
    }
}

/** Short, packet-only completion scene. Never reconstruct from a persisted cooldown or create an interaction. */
internal class FarmCartDeparture(
    private val path: FarmCartPath,
    private val started: Long,
    private val particles: Boolean,
    private val sounds: Boolean,
) {
    private val parts = mutableListOf<Pair<FarmCartDepartureModel.Part, PacketBlockDisplay>>()
    private var lastAge = 0
    private var advance = 0.0

    fun spawn(displays: PaperPacketDisplays, spec: FarmContractSceneSpec) {
        val pose = FarmCartDepartureModel.pose(0, path.distance)
        for (part in FarmCartDepartureModel.parts(spec.loadItem.type, spec.loadCount)) {
            val block = part.material.createBlockData()
            if (block is Barrel) block.facing = BlockFace.UP
            val display = displays.spawnBlock(path.origin, block)
            parts += part to display
            display.viewRange = minOf(spec.viewRange, .65f)
            display.transformation = part.transform(pose)
            display.interpolationDuration = FarmCartDepartureModel.STEP
        }
    }

    /** Fixed world pivot. Only client-side local transforms move, and only while this departure is active. */
    fun update(tick: Long): Boolean {
        val age = tick.toInt() - started.toInt()
        if (age < 0 || age > FarmCartDepartureModel.END + FarmCartDepartureModel.STEP) return false
        if (age < lastAge + FarmCartDepartureModel.STEP || lastAge >= FarmCartDepartureModel.END) return true
        val pose = FarmCartDepartureModel.pose(age, path.distance)
        if (!path.clear(advance, pose.advance.toDouble())) return false
        if (age > 4) for ((part, display) in parts) display.transformation = part.transform(pose)
        advance = pose.advance.toDouble()
        val launch = lastAge < 6 && age >= 6
        val wheel = lastAge < 18 && age >= 18
        val exit = lastAge < 30 && age >= 30
        if (launch || wheel || exit) {
            val at = path.at(advance)
            for (player in at.world.players) {
                if (player.location.distanceSquared(at) > 16.0 * 16.0) continue
                if (sounds && launch) player.playSound(at, Sound.BLOCK_FENCE_GATE_OPEN, .50f, .8f)
                if (particles && !launch) {
                    for (side in listOf(-1, 1)) {
                        val x = path.direction.modZ * FarmCartDepartureModel.WHEEL_X * side
                        val z = -path.direction.modX * FarmCartDepartureModel.WHEEL_X * side
                        player.spawnParticle(Particle.DUST_PLUME, at.clone().add(x, .05, z), 1, .02, .02, .02, .01)
                    }
                }
            }
        }
        lastAge = age
        return true
    }

    fun clear() {
        parts.forEach { (_, display) -> display.remove() }
        parts.clear()
    }
}
