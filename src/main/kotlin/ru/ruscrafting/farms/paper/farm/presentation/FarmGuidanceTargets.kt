package ru.ruscrafting.farms.paper.farm.presentation

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmGiantCropBlueprint
import ru.ruscrafting.farms.domain.FarmGuidancePlanner
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.care.FARM_OUTDOOR_CARE_ROLES
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.care.FarmCarePresentation
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.incident.frost.FarmFrostIncident
import ru.ruscrafting.farms.paper.farm.incident.pest.FarmPestIncident
import ru.ruscrafting.farms.paper.farm.incident.special.FarmNightShiftEffects
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.platform.FarmBlockPassability
import ru.ruscrafting.farms.paper.platform.PaperFarmBlockPassability

/** Null height reserves the world cue for the activity's own outline, portal or lighting. */
internal data class FarmGuide(
    val at: Location,
    val color: Color,
    val glyph: String = "◇",
    val arrowHeight: Double? = 2.4,
    val farOnly: Boolean = false,
    val id: Int? = null,
)

/** Both navigation surfaces use the same validated positions and the same player's next action. */
internal class FarmGuidanceTargets(
    private val care: FarmCareController,
    private val delivery: FarmDeliveryController,
    private val special: FarmSpecialIncidentController,
    private val points: FarmPointProvider,
    val harvest: FarmHarvestGuidance,
    private val pests: FarmPestIncident,
    private val frost: FarmFrostIncident,
    private val passability: FarmBlockPassability = PaperFarmBlockPassability,
    private val missingBedThreshold: () -> Int = { 10 },
) {
    fun underground(runtime: FarmRuntime, player: Player): Boolean =
        runtime.state.careType == FarmCareType.MOLES && care.inBurrow(player)

    fun carrying(runtime: FarmRuntime, player: Player): Boolean = when (runtime.state.phase) {
        FarmPhase.CARE -> when (runtime.state.careType) {
            FarmCareType.POLLINATION -> care.hasPollen(player, runtime)
            FarmCareType.ANIMAL_RESCUE -> care.leadingAnimal(runtime, player)
            FarmCareType.SCARECROWS -> care.carryingScarecrow(runtime, player)
            else -> false
        }
        FarmPhase.DELIVERY -> delivery.isCarrying(runtime.settings.id, player.uniqueId)
        FarmPhase.INCIDENT -> runtime.state.incidentType == FarmIncidentType.FROST &&
            frost.isCarrying(player, runtime.settings.id)
        else -> false
    }

    fun personal(runtime: FarmRuntime, player: Player, carrying: Boolean, shared: List<FarmGuide>): List<FarmGuide> {
        val state = runtime.state
        if (state.phase == FarmPhase.CARE) when (state.careType) {
            FarmCareType.SEEDER -> return listOfNotNull(care.seederDestination(runtime, player)
                ?.takeIf(runtime.region::contains)?.let { FarmGuide(it, AMBER) })
            FarmCareType.POLLINATION -> if (!carrying) {
                // A hive stays usable after the first visit and after another worker has taken pollen.
                return state.careTargets.mapNotNull { hive ->
                    if (hive.role != FarmCareRole.HIVE) null
                    else hive.position.inZone(runtime)?.let { FarmGuide(it, AMBER, "□", 3.65) }
                }
            }
            FarmCareType.ANIMAL_RESCUE -> if (carrying) return station(runtime, FarmPointKind.PEN, GREEN)
            FarmCareType.SCARECROWS -> {
                val available = shared.filter { it.id != null && care.availableScarecrow(runtime, it.id, player) }
                if (!carrying && available.isNotEmpty()) return station(runtime, FarmPointKind.PEN, AMBER)
                return available
            }
            else -> Unit
        }
        if (state.phase == FarmPhase.DELIVERY && carrying) return station(runtime, FarmPointKind.RECEIVING, VIOLET)
        if (state.phase == FarmPhase.INCIDENT && state.incidentType == FarmIncidentType.FROST && !carrying) {
            return listOfNotNull(points.configured(runtime, FarmPointKind.FIREWOOD)?.inZone(runtime)
                ?.let { FarmGuide(it, AMBER, "□") })
        }
        return shared
    }

    /** The caller shares this snapshot across the zone. Turning never reads the world. */
    fun shared(runtime: FarmRuntime): List<FarmGuide> {
        val state = runtime.state
        return when (state.phase) {
            FarmPhase.PREPARATION, FarmPhase.PLANTING -> {
                val till = state.phase == FarmPhase.PREPARATION
                val remaining = if (till) state.preparationPatch.filterNot(state.tilledPlots::contains)
                    else state.tilledPlots.filterNot(state.plantedPlots::contains)
                val last = FarmGuidancePlanner.individualMissingPlots(remaining, missingBedThreshold())
                val selected = last.ifEmpty { FarmGuidancePlanner.centers(remaining) }
                selected.mapNotNull { soil ->
                    soil.outdoor(runtime)?.let { FarmGuide(it, if (till) AMBER else VIOLET, "♧") }
                }
            }
            FarmPhase.HARVESTING -> harvest.sample(runtime).map { FarmGuide(it.location(runtime), it.color, "♧") }
            FarmPhase.DELIVERY -> delivery.uncarriedLocations(runtime).filter(runtime.region::contains)
                .map { FarmGuide(it, AMBER, "□") }
            FarmPhase.CARE -> careTargets(runtime)
            FarmPhase.INCIDENT -> incidentTargets(runtime)
            FarmPhase.IDLE, FarmPhase.COOLDOWN -> listOfNotNull(
                points.resolve(runtime, FarmPointKind.TRAVEL).inZone(runtime)?.let { FarmGuide(it, GREEN, "⚑", null) },
                points.resolve(runtime, FarmPointKind.RECEIVING).inZone(runtime)?.let { FarmGuide(it, VIOLET, "□", null) },
                points.resolve(runtime, FarmPointKind.PERK_VENDOR).inZone(runtime)?.let { FarmGuide(it, AMBER, "★", null) },
            )
        }
    }

    private fun careTargets(runtime: FarmRuntime): List<FarmGuide> {
        val state = runtime.state
        if (state.careType == FarmCareType.APPLE_HARVEST || state.careType == FarmCareType.SEEDER) return emptyList()
        return state.careTargets.mapNotNull { target ->
            if (target.complete || target.role == FarmCareRole.APPLE || target.role == FarmCareRole.HIVE ||
                target.role == FarmCareRole.SEEDER_HORSE || target.role == FarmCareRole.SEEDER_WAYPOINT) return@mapNotNull null
            val at = target.position.inZone(runtime) ?: return@mapNotNull null
            if (target.role == FarmCareRole.ANIMAL) {
                val live = care.availableAnimal(runtime, target.id)
                    ?: at.takeUnless { it.loaded() } ?: return@mapNotNull null
                return@mapNotNull live.takeIf(runtime.region::contains)?.let { FarmGuide(it, GREEN, "○") }
            }
            if (target.role in FARM_OUTDOOR_CARE_ROLES && at.loaded() && !FarmSurfacePolicy.isSurfaceSpawn(at, passability)) {
                return@mapNotNull null
            }
            val color = care.color(target.role)
            if (target.role == FarmCareRole.MOLE_MOUND) FarmGuide(at, color, "↓", 2.9)
            else FarmGuide(at, color, id = target.id)
        }
    }

    private fun incidentTargets(runtime: FarmRuntime): List<FarmGuide> {
        val state = runtime.state
        val event = state.specialIncident
        return when (state.incidentType) {
            FarmIncidentType.GIANT_CROP -> giantTargets(runtime, event ?: return emptyList())
            FarmIncidentType.CHANNELS -> event?.points?.mapIndexedNotNull { index, point ->
                if (index in event.solution) return@mapIndexedNotNull null
                val at = point.inZone(runtime) ?: return@mapIndexedNotNull null
                if (at.loaded()) {
                    val soil = at.block.getRelative(BlockFace.DOWN)
                    if (soil.type != Material.DIRT || !FarmSurfacePolicy.isOutdoorBed(soil)) return@mapIndexedNotNull null
                }
                FarmGuide(at, BLUE, "◇", null)
            }.orEmpty()
            FarmIncidentType.NIGHT_SHIFT -> FarmNightShiftEffects.targets(runtime, event ?: return emptyList())
                .map { FarmGuide(it, BLUE, "★", null) }
            FarmIncidentType.MARKET -> if (event?.marketAccepted == true) {
                harvest.market.targets(runtime).map { FarmGuide(it, AMBER, "♧") }
            } else station(runtime, FarmPointKind.CUSTOMER, AMBER)
            FarmIncidentType.DROUGHT -> state.droughtPlots.mapNotNull { it.outdoor(runtime)?.let { at -> FarmGuide(at, BLUE) } }
            FarmIncidentType.PESTS -> buildList {
                state.pestNests.mapNotNullTo(this) { nest -> nest.position.outdoor(runtime)?.let { FarmGuide(it, RED, "!") } }
                pests.locations(runtime).filter(runtime.region::contains).mapTo(this) { FarmGuide(it, RED, "☠", farOnly = true) }
            }
            FarmIncidentType.BARN_FIRE -> event?.active?.mapNotNull { index ->
                event.points.getOrNull(index)?.inZone(runtime)?.let { FarmGuide(it, RED, "!", null) }
            }.orEmpty()
            FarmIncidentType.FROST -> state.frost?.campfires.orEmpty().mapNotNull { fire ->
                fire.position.atBed(runtime)?.let { FarmGuide(it, BLUE, "◇") }
            }
            FarmIncidentType.FOOD_DELIVERY, FarmIncidentType.RIVAL_RAID ->
                station(runtime, FarmPointKind.FOOD_DELIVERY_PORTAL, VIOLET, null)
            FarmIncidentType.PROCESSING -> station(runtime, FarmPointKind.PROCESSING, AMBER, 4.5)
            FarmIncidentType.HELL_GREENHOUSE -> listOfNotNull(state.hellGreenhouse?.entrance?.inZone(runtime)
                ?.let { FarmGuide(it, VIOLET, "↓", 2.9) })
            FarmIncidentType.BIRDS, FarmIncidentType.BOAR_BREAKOUT, FarmIncidentType.TORNADO, null -> emptyList()
        }
    }

    private fun giantTargets(runtime: FarmRuntime, event: FarmSpecialIncidentState): List<FarmGuide> {
        val state = runtime.state
        if (state.incidentProgress >= state.incidentRequired) return emptyList()
        val crop = event.crop?.takeIf(FarmGiantCropBlueprint::supports) ?: return emptyList()
        val anchor = event.points.firstOrNull()?.inZone(runtime) ?: return emptyList()
        val world = runtime.region.world
        val remaining = special.giantTargets(runtime).mapNotNull { cell ->
            if (cell.world != world.name) return@mapNotNull null
            Location(world, cell.x + .5, cell.y + .5, cell.z + .5).takeIf(runtime.region::contains)
        }
        if (remaining.isNotEmpty()) {
            val top = remaining.maxOf { it.y } + 1.5
            return remaining.map { FarmGuide(it, AMBER, arrowHeight = top - it.y) }
        }
        // The persisted anchor works before the sculpture's chunks have arrived.
        val unloaded = FarmGiantCropBlueprint.voxels(crop).any { voxel ->
            !world.isChunkLoaded((anchor.blockX + voxel.dx) shr 4, (anchor.blockZ + voxel.dz) shr 4)
        }
        return if (unloaded) listOf(FarmGuide(anchor, AMBER, arrowHeight = null)) else emptyList()
    }

    private fun station(runtime: FarmRuntime, kind: FarmPointKind, color: Color, height: Double? = 2.5) =
        listOfNotNull(points.resolve(runtime, kind).inZone(runtime)?.let { FarmGuide(it, color, "⚑", height) })

    private fun FarmPointPosition.inZone(runtime: FarmRuntime): Location? =
        if (world == runtime.region.world.name) Location(runtime.region.world, x, y, z).takeIf(runtime.region::contains)
        else null

    private fun FarmPlotPosition.atBed(runtime: FarmRuntime): Location? =
        if (world == runtime.region.world.name) Location(runtime.region.world, x + .5, y + 1.05, z + .5)
            .takeIf(runtime.region::contains) else null

    private fun FarmPlotPosition.outdoor(runtime: FarmRuntime): Location? =
        atBed(runtime)?.takeIf { !it.loaded() || FarmSurfacePolicy.isOutdoorBed(it.block.getRelative(BlockFace.DOWN)) }

    private fun Location.loaded() = world.isChunkLoaded(blockX shr 4, blockZ shr 4)

    private companion object {
        val AMBER = FarmCarePresentation.AMBER_COLOR
        val VIOLET = FarmCarePresentation.PLANT_COLOR
        val GREEN = FarmCarePresentation.SUCCESS_COLOR
        val RED = FarmCarePresentation.DANGER_COLOR
        val BLUE = Color.fromRGB(0x64d9ff)
    }
}
