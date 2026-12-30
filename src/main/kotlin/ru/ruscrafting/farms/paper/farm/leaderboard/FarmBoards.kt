package ru.ruscrafting.farms.paper.farm.leaderboard

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.entity.Display
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PacketDisplayScene
import ru.arc.paper.scene.SceneAudience
import ru.arc.paper.scene.SceneDisplayStyle
import ru.arc.paper.scene.SceneFrame
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.scene.ScenePose
import ru.arc.paper.scene.SceneRefreshController
import ru.arc.paper.scene.SceneRefreshRegion
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.ActivityStatsIndex
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.platform.FarmBlockDataDecoder
import java.util.UUID

/** Farm boards share the existing ranking index and the packet scene's nearby-viewer clock. */
internal class FarmBoards(
    private val displays: PaperPacketDisplays,
    private val stats: ActivityStatsIndex,
    private val locale: ArcFarmsLocale,
    private val decoder: FarmBlockDataDecoder,
    private val clock: () -> Long,
) : AutoCloseable {
    private val boards = mutableListOf<FarmBoard>()

    fun activate(farms: List<FarmRuntime>) {
        close()
        farms.forEach { farm ->
            val point = farm.settings.leaderboard ?: return@forEach
            val anchor = Location(farm.region.world, point.x, point.y, point.z)
            boards += FarmBoard(displays, stats, locale, decoder, clock, anchor)
        }
    }

    override fun close() {
        boards.forEach { it.close() }
        boards.clear()
    }
}

internal class FarmBoard(
    displays: PaperPacketDisplays,
    private val stats: ActivityStatsIndex,
    locale: ArcFarmsLocale,
    decoder: FarmBlockDataDecoder,
    private val clock: () -> Long,
    private val anchor: Location,
) : AutoCloseable, SceneRefreshController {
    private val scene = PacketDisplayScene<String>(displays)
    private val audience = SceneAudience.Public()
    private val lettering = FarmBoardLettering(locale)
    private var lastBucket = Long.MIN_VALUE
    private var shown: FarmBoardPage? = null
    private val names = mutableMapOf<UUID, String>()

    private val body = FarmBoardGeometry.parts.map { part ->
        val corner = part.rotation.transform(Vector3f(part.size).mul(-.5f)).add(part.center)
        val pose = ScenePose(anchor, Transformation(corner, Quaternionf(part.rotation), Vector3f(part.size), Quaternionf()))
        val style = if (part.id.startsWith("lantern-")) LIT else TIMBER
        ScenePart.Block(part.id, pose, style, decoder.decode(part.block))
    }

    init {
        scene.refreshWith(SceneRefreshRegion(anchor, audience, RANGE), this)
    }

    override fun refresh() {
        val bucket = Math.floorDiv(clock(), 5_000L)
        if (bucket == lastBucket) return
        val weekly = Math.floorMod(bucket, 4L) >= 2L
        val rows = if (weekly) stats.weeklyLeaderboard(ActivityKind.FARM, 5) else stats.leaderboard(ActivityKind.FARM, 5)
        // Keep only the two latest top fives. Online lookups also notice name changes.
        if (names.size > 5) names.keys.retainAll(rows.map { it.first }.toSet())
        val page = FarmBoardPage(weekly, rows.map { (id, score) ->
            val name = Bukkit.getPlayer(id)?.name ?: names[id] ?: Bukkit.getOfflinePlayer(id).name ?: id.toString().take(8)
            names[id] = name
            FarmBoardEntry(name, score)
        })
        if (page != shown || scene.entityId("panel") == null || !scene.isValid()) {
            scene.apply(SceneFrame(body + lettering.render(anchor, page), audience))
            shown = page
        }
        lastBucket = bucket
    }

    override fun close() = scene.close()

    companion object {
        private const val RANGE = 36.0
        internal val LIT = SceneDisplayStyle(brightness = Display.Brightness(15, 15), viewRange = (RANGE / 64).toFloat())
        private val TIMBER = LIT.copy(brightness = Display.Brightness(11, 15))
    }
}
