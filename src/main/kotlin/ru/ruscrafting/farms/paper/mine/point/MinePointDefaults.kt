package ru.ruscrafting.farms.paper.mine.point

import com.google.gson.Gson
import ru.ruscrafting.farms.domain.MineZoneLocations

/**
 * Optional map-owned geometry. The source is deliberately a bundled resource,
 * not runtime data/config, and is selected only for the named compact-mine world.
 */
internal class MinePointDefaults {
    fun zone(zoneId: String, worldName: String): MineZoneLocations? =
        if (worldName == COMPACT_MINE_WORLD) compact.zones[zoneId] else null

    /** Walkways belong to the bundled map only. They are never persisted as admin point overrides. */
    private data class CompactMap(
        val zones: Map<String, MineZoneLocations> = emptyMap(),
        val gallery: MineGalleryPath? = null,
    )

    companion object {
        private const val COMPACT_MINE_WORLD = "rc_atelier_compact_mine"
        private const val RESOURCE = "mine/compact-map-points.json"
        private val compact by lazy {
            MinePointDefaults::class.java.classLoader.getResourceAsStream(RESOURCE)?.use { input ->
                Gson().fromJson(input.reader(Charsets.UTF_8), CompactMap::class.java)
            } ?: CompactMap()
        }

        fun gallery(zoneId: String, worldName: String): MineGalleryPath? =
            if (worldName == COMPACT_MINE_WORLD) compact.gallery?.takeIf { it.zone == zoneId } else null
    }
}
