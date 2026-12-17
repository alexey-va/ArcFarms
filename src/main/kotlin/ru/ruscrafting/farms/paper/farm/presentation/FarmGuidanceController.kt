package ru.ruscrafting.farms.paper.farm.presentation

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmChannelMarkerPolicy
import ru.ruscrafting.farms.domain.FarmChannelTrailPolicy
import ru.ruscrafting.farms.domain.FarmGuidancePlanner
import ru.ruscrafting.farms.domain.FarmGiantCropBlueprint
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmEventArchetype
import ru.ruscrafting.farms.domain.FarmEventTypeRegistry
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotGeometry
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.incident.action.FarmActionIncidentController
import ru.ruscrafting.farms.paper.farm.incident.special.FarmNightShiftEffects
import ru.ruscrafting.farms.paper.farm.care.FarmSeederRole
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.care.FarmCarePlanService
import ru.ruscrafting.farms.paper.farm.care.FARM_OUTDOOR_CARE_ROLES
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.expedition.FarmUndergroundSurfacePillar
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.incident.special.SPECIAL_FARM_INCIDENT_TYPES
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.location
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Owns personal navigation, world markers and explicit admin guidance bursts. */
internal class FarmGuidanceController(
    private val settings: () -> ArcFarmsConfig,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val tasks: WorksiteTaskPort,
    private val care: FarmCareController,
    private val carePlans: FarmCarePlanService,
    private val delivery: FarmDeliveryController,
    private val harvest: FarmHarvestGuidance,
    private val points: FarmPointProvider,
    private val runtimes: () -> Collection<FarmRuntime>,
    special: FarmSpecialIncidentController,
    actions: FarmActionIncidentController,
) {
    private val compass = FarmCompass(access, audience, care, delivery, special, points, actions, harvest.market)

    fun updateCompass(expectedBars: MutableSet<ActivityBarKey>) {
        if (settings().bossbars) compass.update(runtimes(), expectedBars) else compass.clear()
    }

    fun refreshCompass() = tasks.guarded("farm_compass", compass::refresh)

    fun clearCompass() {
        compass.clear()
        harvest.market.clear()
    }

    fun emit() {
        if (!settings().particles) return
        val farms = runtimes()
        farms.filter { it.state.phase == FarmPhase.PREPARATION }.forEach { runtime ->
            val marker = FarmPlotGeometry.center(
                runtime.state.preparationPatch.filterNot(runtime.state.tilledPlots::contains).filter(::isOutdoorPlot),
            )?.location()
                ?: return@forEach
            players(runtime).filterNot(access::isAdminEditing).forEach { spawnColumn(it, marker, TILL_COLOR) }
        }
        farms.filter { it.state.phase == FarmPhase.PLANTING }.forEach { runtime ->
            val remaining = runtime.state.tilledPlots.filterNot(runtime.state.plantedPlots::contains).filter(::isOutdoorPlot)
            val individual = FarmGuidancePlanner.individualMissingPlots(
                remaining,
                settings().missingBedHighlightThreshold,
            ).mapNotNull(FarmPlotPosition::location)
            val marker = if (individual.isEmpty()) FarmPlotGeometry.center(remaining)?.location() else null
            players(runtime).filterNot(access::isAdminEditing).forEach { player ->
                if (individual.isNotEmpty()) individual.forEach { spawnPlotMarker(player, it, PLANT_COLOR) }
                else if (marker != null) spawnColumn(player, marker, PLANT_COLOR)
            }
        }
        farms.filter { it.state.phase == FarmPhase.HARVESTING }.forEach { runtime ->
            players(runtime).filterNot(access::isAdminEditing).forEach { player ->
                harvest.targets(runtime, player.location).forEach { target ->
                    target.position.location()?.let { spawnColumn(player, it, target.color) }
                }
            }
        }
        farms.filter { it.state.phase == FarmPhase.INCIDENT }.forEach { runtime ->
            val type = runtime.state.incidentType ?: return@forEach
            val baseline = FarmEventTypeRegistry.definition(type)
            if (!baseline.particleColumns) return@forEach
            when {
                baseline.archetype == FarmEventArchetype.UNDERGROUND -> emitUnderground(runtime)
                type in SPECIAL_FARM_INCIDENT_TYPES -> emitSpecial(runtime)
                else -> players(runtime).filterNot(access::isAdminEditing).forEach { player ->
                    incidentMarkers(runtime).filter { it.first.world == player.world }.forEach { (at, color) -> spawnColumn(player, at, color) }
                }
            }
        }
        farms.filter { it.state.phase == FarmPhase.CARE }.forEach(::emitCare)
        farms.filter { it.state.phase == FarmPhase.DELIVERY }.forEach(::emitDelivery)
    }

    fun showDebug(playerId: UUID, zoneId: String, remainingBursts: Int) {
        if (remainingBursts <= 0) return
        val player = Bukkit.getPlayer(playerId)?.takeIf(Player::isOnline) ?: return
        val runtime = runtimes().firstOrNull { it.settings.id == zoneId } ?: return
        emitActiveTarget(player, runtime)
        POINT_COLORS.forEach { (kind, color) ->
            val point = points.resolve(runtime, kind)
            val world = Bukkit.getWorld(point.world) ?: return@forEach
            if (player.world == world) spawnColumn(player, Location(world, point.x, point.y, point.z), color)
        }
        if (remainingBursts > 1) tasks.runLater(10L) { showDebug(playerId, zoneId, remainingBursts - 1) }
    }

    private fun emitCare(runtime: FarmRuntime) {
        val incomplete = runtime.state.careTargets.filterNot(FarmCareTarget::complete)
        players(runtime).filterNot(access::isAdminEditing).forEach { player ->
            if (runtime.state.careType == FarmCareType.SEEDER) {
                if (!access.hasAccess(player, runtime.settings.permission)) return@forEach
                care.seederDestination(runtime, player)?.takeIf(runtime.region::contains)?.let {
                    if (care.seederRole(runtime, player) == FarmSeederRole.DRIVE) {
                        audience.spawnGuidanceDust(player, it, AMBER_COLOR, 1.25f)
                    } else spawnColumn(player, it, care.color(FarmCareRole.SEEDER_HORSE))
                }
                return@forEach
            }
            val hive = runtime.state.careTargets.firstOrNull { it.role == FarmCareRole.HIVE }
            val visible = when (runtime.state.careType) {
                FarmCareType.IRRIGATION -> incomplete
                FarmCareType.POLLINATION -> if (care.hasPollen(player, runtime)) {
                    incomplete.filter { it.role == FarmCareRole.FLOWER_PATCH }
                } else listOfNotNull(hive)
                else -> incomplete
            }
            visible.filter { it.role != FarmCareRole.ANIMAL && isVisibleCareTarget(it) }.forEach { target ->
                val world = Bukkit.getWorld(target.position.world) ?: return@forEach
                if (player.world == world) {
                    spawnPlotMarker(
                        player,
                        Location(world, target.position.x, target.position.y - 1.0, target.position.z),
                        care.color(target.role),
                    )
                }
            }
            if (runtime.state.careType == FarmCareType.ANIMAL_RESCUE) {
                carePlans.fixturePoint(runtime, FarmPointKind.PEN)?.let { pen ->
                    val world = Bukkit.getWorld(pen.world) ?: return@let
                    if (player.world == world) spawnColumn(player, Location(world, pen.x, pen.y, pen.z), SUCCESS_COLOR)
                }
            } else if (runtime.state.careType == FarmCareType.DITCH_RESCUE) {
                runtime.state.careTargets.firstOrNull { it.role == FarmCareRole.ANIMAL }?.position?.let { ditch ->
                    val world = Bukkit.getWorld(ditch.world) ?: return@let
                    if (player.world == world) spawnColumn(player, Location(world, ditch.x, ditch.y, ditch.z), SUCCESS_COLOR)
                }
            } else if (runtime.state.careType != FarmCareType.IRRIGATION) {
                visible.filter { Bukkit.getWorld(it.position.world) == player.world && isVisibleCareTarget(it) }
                    .minByOrNull { target ->
                        val dx = target.position.x - player.location.x
                        val dz = target.position.z - player.location.z
                        dx * dx + dz * dz
                    }?.let { target ->
                        spawnColumn(
                            player,
                            Location(player.world, target.position.x, target.position.y, target.position.z),
                            care.color(target.role),
                        )
                    }
            }
        }
    }

    /** Underground entry guidance is visible while the room is still building. */
    private fun emitUnderground(runtime: FarmRuntime) {
        if (!FarmEventTypeRegistry.definition(runtime.state.incidentType ?: return).entryHint) return
        val entrance = runtime.state.hellGreenhouse?.entrance ?: return
        val world = Bukkit.getWorld(entrance.world) ?: return
        val target = Location(world, entrance.x, entrance.y, entrance.z)
        players(runtime).filter { it.world == world && !access.isAdminEditing(it) }.forEach { player ->
            FarmUndergroundSurfacePillar.render(player, target, PLANT_COLOR, settings().markerHeight)
        }
    }

    private fun emitDelivery(runtime: FarmRuntime) {
        val deliveryPoint = points.resolve(runtime, FarmPointKind.RECEIVING)
        val world = Bukkit.getWorld(deliveryPoint.world) ?: return
        val target = Location(world, deliveryPoint.x, deliveryPoint.y, deliveryPoint.z)
        val crateTargets = delivery.uncarriedLocations(runtime)
        players(runtime).filter { it.world == world && !access.isAdminEditing(it) }.forEach { player ->
            spawnColumn(player, target, DELIVERY_COLOR)
            spawnRing(player, target, runtime.settings.delivery.radius, DELIVERY_COLOR)
            crateTargets.forEach { spawnPlotMarker(player, it, AMBER_COLOR) }
        }
    }

    private fun emitSpecial(runtime: FarmRuntime) {
        val special = runtime.state.specialIncident ?: return
        val nightTargets = if (runtime.state.incidentType == FarmIncidentType.NIGHT_SHIFT) {
            FarmNightShiftEffects.targets(runtime, special)
        } else emptyList()
        val marketTargets by lazy(LazyThreadSafetyMode.NONE) { harvest.market.targets(runtime) }
        players(runtime).filterNot(access::isAdminEditing).forEach { player ->
            when (runtime.state.incidentType) {
                FarmIncidentType.GIANT_CROP -> special.points.firstOrNull()?.let { point ->
                    val anchor = Location(player.world, point.x, point.y, point.z)
                    if (!isVisibleGiantCrop(player.world, point, special.crop)) return@let
                    spawnColumn(player, anchor, AMBER_COLOR)
                    spawnRing(player, anchor.clone().add(0.0, -1.0, 0.0), 2.3, AMBER_COLOR)
                    emitGiantCropBlocks(player, point, special.crop, runtime.settings.specialIncidents.giantCropParticleStride)
                }
                FarmIncidentType.CHANNELS -> {
                    special.points.firstOrNull()?.let { source ->
                        val sourceLocation = Location(player.world, source.x, source.y, source.z)
                        if (FarmSurfacePolicy.isAtOrAboveSurface(sourceLocation)) {
                            spawnColumn(player, sourceLocation, WATER_COLOR)
                        }
                    }
                    FarmChannelTrailPolicy.visibleLinks(special.points.size, special.solution).forEach { (from, to) ->
                        spawnChannelTrail(player, special.points[from], special.points[to], WATER_COLOR)
                    }
                    FarmChannelTrailPolicy.visibleLinks(special.points.size, special.active).forEach { (from, to) ->
                        spawnWaterTrail(player, special.points[from], special.points[to])
                    }
                    special.points.forEachIndexed { index, point ->
                        val location = Location(player.world, point.x, point.y, point.z)
                        if (!FarmSurfacePolicy.isSurfaceSpawn(location)) return@forEachIndexed
                        when {
                            index !in special.solution -> {
                                spawnChannelSoilHint(player, location.clone().add(0.0, -1.0, 0.0))
                                if (FarmChannelMarkerPolicy.showsEarthGuidance(
                                        index,
                                        solved = false,
                                        stride = runtime.settings.specialIncidents.channelMarkerColumnStride,
                                    )
                                ) {
                                    spawnSlimColumn(player, location, AMBER_COLOR)
                                }
                            }
                            index !in special.active ->
                                spawnPlotMarker(player, location.clone().add(0.0, -1.0, 0.0), WATER_COLOR)
                            else -> player.spawnParticle(
                                Particle.SPLASH,
                                location.clone().add(0.0, -0.65, 0.0),
                                2,
                                0.22,
                                0.05,
                                0.22,
                                0.02,
                            )
                        }
                    }
                }
                FarmIncidentType.NIGHT_SHIFT -> if (access.hasAccess(player, runtime.settings.permission)) {
                    FarmNightShiftEffects.fireflies(player, nightTargets)
                }
                FarmIncidentType.MARKET -> if (access.hasAccess(player, runtime.settings.permission)) {
                    if (!special.marketAccepted) {
                        val customer = points.resolve(runtime, FarmPointKind.CUSTOMER)
                        spawnColumn(player, Location(player.world, customer.x, customer.y, customer.z), AMBER_COLOR)
                    } else {
                        val at = player.location
                        marketTargets.minByOrNull(at::distanceSquared)?.let {
                            audience.spawnGuidanceSpark(player, it.clone().add(0.0, 0.6, 0.0))
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private fun emitGiantCropBlocks(
        player: Player,
        anchor: FarmPointPosition,
        crop: String?,
        stride: Int,
    ) {
        if (crop == null || !FarmGiantCropBlueprint.supports(crop)) return
        val baseX = kotlin.math.floor(anchor.x).toInt()
        val baseY = kotlin.math.floor(anchor.y).toInt()
        val baseZ = kotlin.math.floor(anchor.z).toInt()
        val phase = java.lang.Math.floorMod((player.world.gameTime / 10L).toInt(), stride)
        FarmGiantCropBlueprint.voxels(crop).forEachIndexed { index, voxel ->
            if (index % stride != phase) return@forEachIndexed
            val block = player.world.getBlockAt(baseX + voxel.dx, baseY + voxel.dy, baseZ + voxel.dz)
            if (block.type.name != voxel.material) return@forEachIndexed
            player.spawnParticle(
                Particle.DUST,
                block.location.add(0.5, 0.55, 0.5),
                1,
                0.22,
                0.22,
                0.22,
                0.0,
                Particle.DustOptions(AMBER_COLOR, 1.25f),
            )
        }
    }

    private fun emitActiveTarget(player: Player, runtime: FarmRuntime) {
        val markers = when (runtime.state.phase) {
            FarmPhase.PREPARATION -> listOfNotNull(
                FarmPlotGeometry.center(
                    runtime.state.preparationPatch.filterNot(runtime.state.tilledPlots::contains).filter(::isOutdoorPlot),
                )?.location()
                    ?.let { it to TILL_COLOR },
            )
            FarmPhase.PLANTING -> listOfNotNull(
                FarmPlotGeometry.center(
                    runtime.state.tilledPlots.filterNot(runtime.state.plantedPlots::contains).filter(::isOutdoorPlot),
                )?.location()
                    ?.let { it to PLANT_COLOR },
            )
            FarmPhase.CARE -> if (runtime.state.careType == FarmCareType.SEEDER) {
                listOfNotNull(care.seederDestination(runtime, player)?.let { it to care.color(FarmCareRole.SEEDER_HORSE) })
            } else runtime.state.careTargets.filterNot(FarmCareTarget::complete)
                .filter(::isVisibleCareTarget).mapNotNull { target ->
                    Bukkit.getWorld(target.position.world)?.let { world ->
                        Location(world, target.position.x, target.position.y, target.position.z) to care.color(target.role)
                    }
                }
            FarmPhase.HARVESTING -> harvest.targets(runtime, player.location).mapNotNull { target ->
                target.position.location()?.let { it to target.color }
            }
            FarmPhase.INCIDENT -> incidentMarkers(runtime)
            FarmPhase.DELIVERY -> points.resolve(runtime, FarmPointKind.RECEIVING).let { point ->
                Bukkit.getWorld(point.world)?.let { listOf(Location(it, point.x, point.y, point.z) to DELIVERY_COLOR) }.orEmpty()
            }
            FarmPhase.IDLE, FarmPhase.COOLDOWN -> emptyList()
        }
        markers.filter { it.first.world == player.world }.forEach { (location, color) -> spawnColumn(player, location, color) }
    }

    private fun incidentMarkers(runtime: FarmRuntime): List<Pair<Location, Color>> = when (runtime.state.incidentType) {
        FarmIncidentType.DROUGHT -> cluster(
            runtime.state.droughtPlots.filterTo(linkedSetOf(), ::isOutdoorPlot),
            runtime.settings.droughtPatches,
        )
            .mapNotNull(FarmPlotGeometry::center).mapNotNull(FarmPlotPosition::location).map { it to DROUGHT_COLOR }
        FarmIncidentType.PESTS -> runtime.state.pestNests.map { it.position }.filter(::isOutdoorPlot)
            .mapNotNull(FarmPlotPosition::location).map { it to DANGER_COLOR }
        FarmIncidentType.GIANT_CROP -> runtime.state.specialIncident?.points.orEmpty().mapNotNull { point ->
            Bukkit.getWorld(point.world)?.takeIf { world ->
                isVisibleGiantCrop(world, point, runtime.state.specialIncident?.crop)
            }?.let { world -> Location(world, point.x, point.y, point.z) to AMBER_COLOR }
        }
        // Channel columns are rendered by emitSpecial with an explicit stride.
        // Returning them here would draw a second full-height column over every unsolved segment.
        FarmIncidentType.CHANNELS -> emptyList()
        FarmIncidentType.NIGHT_SHIFT -> runtime.state.specialIncident?.let {
            FarmNightShiftEffects.targets(runtime, it)
        }.orEmpty().map { it to NIGHT_COLOR }
        FarmIncidentType.BIRDS -> emptyList()
        FarmIncidentType.FOOD_DELIVERY -> emptyList()
        FarmIncidentType.PROCESSING -> points.resolve(runtime, FarmPointKind.PROCESSING).let { point ->
            listOf(Location(runtime.region.world, point.x, point.y, point.z) to AMBER_COLOR)
        }
        FarmIncidentType.BARN_FIRE -> points.resolve(runtime, FarmPointKind.PEN).let { point ->
            listOf(Location(runtime.region.world, point.x, point.y, point.z) to DANGER_COLOR)
        }
        FarmIncidentType.FROST -> buildList {
            runtime.state.frost?.campfires.orEmpty().mapNotNullTo(this) { fire ->
                fire.position.location()?.let { it to FROST_COLOR }
            }
            points.resolve(runtime, FarmPointKind.FIREWOOD).let { point ->
                Bukkit.getWorld(point.world)?.let { world -> add(Location(world, point.x, point.y, point.z) to AMBER_COLOR) }
            }
        }
        FarmIncidentType.MARKET -> if (runtime.state.specialIncident?.marketAccepted == true) {
            harvest.market.targets(runtime).take(1).map { it to AMBER_COLOR }
        } else points.resolve(runtime, FarmPointKind.CUSTOMER).let { point ->
            listOf(Location(runtime.region.world, point.x, point.y, point.z) to AMBER_COLOR)
        }
        FarmIncidentType.BOAR_BREAKOUT -> emptyList()
        FarmIncidentType.RIVAL_RAID -> points.configured(runtime, FarmPointKind.RIVAL_FARM)?.let { point ->
            Bukkit.getWorld(point.world)?.let { world -> listOf(Location(world, point.x, point.y, point.z) to DANGER_COLOR) }
        }.orEmpty()
        FarmIncidentType.TORNADO -> emptyList()
        FarmIncidentType.HELL_GREENHOUSE -> runtime.state.hellGreenhouse?.entrance?.let { point ->
            Bukkit.getWorld(point.world)?.let { listOf(Location(it, point.x, point.y, point.z) to PLANT_COLOR) }
        }.orEmpty()
        null -> emptyList()
    }

    private fun spawnWaterTrail(player: Player, from: FarmPointPosition, to: FarmPointPosition) {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        val steps = (sqrt(dx * dx + dy * dy + dz * dz) * 2.0).toInt().coerceIn(1, 48)
        repeat(steps) { step ->
            val ratio = (step + 1).toDouble() / steps
            val location = Location(
                player.world,
                from.x + dx * ratio,
                from.y + dy * ratio + 0.2,
                from.z + dz * ratio,
            )
            if (!FarmSurfacePolicy.isAtOrAboveSurface(location)) return@repeat
            player.spawnParticle(
                Particle.SPLASH,
                location,
                1,
                0.04,
                0.02,
                0.04,
                0.0,
            )
        }
    }

    private fun spawnChannelTrail(player: Player, from: FarmPointPosition, to: FarmPointPosition, color: Color) {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        val steps = (sqrt(dx * dx + dy * dy + dz * dz) * 3.0).toInt().coerceIn(1, 64)
        repeat(steps) { step ->
            val ratio = (step + 1).toDouble() / steps
            val location = Location(
                player.world,
                from.x + dx * ratio,
                from.y + dy * ratio + 0.08,
                from.z + dz * ratio,
            )
            if (!FarmSurfacePolicy.isAtOrAboveSurface(location)) return@repeat
            player.spawnParticle(
                Particle.DUST,
                location,
                1,
                0.03,
                0.02,
                0.03,
                0.0,
                Particle.DustOptions(color, 1.25f),
                true,
            )
        }
    }

    private fun isOutdoorPlot(plot: FarmPlotPosition): Boolean =
        plot.block()?.let(FarmSurfacePolicy::isOutdoorBed) == true

    private fun isVisibleCareTarget(target: FarmCareTarget): Boolean {
        if (target.role !in FARM_OUTDOOR_CARE_ROLES) return true
        val world = Bukkit.getWorld(target.position.world) ?: return false
        return FarmSurfacePolicy.isSurfaceSpawn(
            Location(world, target.position.x, target.position.y, target.position.z),
        )
    }

    private fun isVisibleGiantCrop(world: org.bukkit.World, anchor: FarmPointPosition, crop: String?): Boolean {
        if (world.name != anchor.world || crop == null || !FarmGiantCropBlueprint.supports(crop)) return false
        val baseX = kotlin.math.floor(anchor.x).toInt()
        val baseY = kotlin.math.floor(anchor.y).toInt()
        val baseZ = kotlin.math.floor(anchor.z).toInt()
        return FarmGiantCropBlueprint.voxels(crop).groupBy { it.dx to it.dz }.values.all { column ->
            val top = column.maxBy { it.dy }
            FarmSurfacePolicy.isAtOrAboveSurface(
                Location(world, baseX + top.dx + 0.5, (baseY + top.dy).toDouble(), baseZ + top.dz + 0.5),
            )
        }
    }

    private fun spawnColumn(player: Player, base: Location, color: Color) {
        FarmUndergroundSurfacePillar.render(player, base, color, settings().markerHeight)
    }

    private fun spawnSlimColumn(player: Player, base: Location, color: Color) {
        val center = base.clone().toCenterLocation().add(0.0, 1.0, 0.0)
        repeat(9) { step ->
            player.spawnParticle(
                Particle.DUST,
                center.clone().add(0.0, step * 0.5, 0.0),
                1,
                0.06,
                0.04,
                0.06,
                0.0,
                Particle.DustOptions(color, if (step % 4 == 0) 1.8f else 1.35f),
                true,
            )
        }
    }

    private fun spawnPlotMarker(player: Player, soil: Location, color: Color) {
        val center = soil.clone().toCenterLocation().add(0.0, 1.05, 0.0)
        repeat(4) { layer ->
            player.spawnParticle(
                Particle.DUST,
                center.clone().add(0.0, layer * 0.38, 0.0),
                3,
                0.18,
                0.08,
                0.18,
                0.0,
                Particle.DustOptions(color, if (layer == 0) 2.0f else 1.65f),
                true,
            )
        }
    }

    private fun spawnChannelSoilHint(player: Player, soil: Location) {
        player.spawnParticle(
            Particle.DUST,
            soil.clone().toCenterLocation().add(0.0, 1.08, 0.0),
            2,
            0.24,
            0.04,
            0.24,
            0.0,
            Particle.DustOptions(EARTH_COLOR, 1.25f),
            true,
        )
    }

    private fun spawnRing(player: Player, center: Location, radius: Double, color: Color) {
        repeat(24) { index ->
            val angle = 2.0 * PI * index / 24.0
            player.spawnParticle(
                Particle.DUST,
                center.clone().add(cos(angle) * radius, 0.35, sin(angle) * radius),
                2,
                0.08,
                0.04,
                0.08,
                0.0,
                Particle.DustOptions(color, 1.75f),
                true,
            )
        }
    }

    private fun cluster(plots: Set<FarmPlotPosition>, requestedClusters: Int): List<Set<FarmPlotPosition>> {
        if (plots.isEmpty()) return emptyList()
        val centers = mutableListOf(plots.first())
        while (centers.size < minOf(requestedClusters, plots.size)) {
            val next = plots.asSequence().filterNot(centers::contains).maxByOrNull { plot ->
                centers.minOf { center -> FarmPlotGeometry.horizontalDistanceSquared(plot, center) }
            } ?: break
            centers += next
        }
        val clusters = centers.associateWith { linkedSetOf<FarmPlotPosition>() }
        plots.forEach { plot -> clusters.getValue(centers.minBy { FarmPlotGeometry.horizontalDistanceSquared(plot, it) }) += plot }
        return clusters.values.filter { it.isNotEmpty() }
    }

    private fun players(runtime: FarmRuntime): List<Player> = audience.players(runtime.region)

    private companion object {
        val TILL_COLOR: Color = Color.fromRGB(255, 173, 66)
        val PLANT_COLOR: Color = Color.fromRGB(199, 120, 255)
        val DROUGHT_COLOR: Color = Color.fromRGB(255, 122, 69)
        val AMBER_COLOR: Color = Color.fromRGB(255, 200, 87)
        val DELIVERY_COLOR: Color = Color.fromRGB(199, 120, 255)
        val DANGER_COLOR: Color = Color.fromRGB(255, 95, 109)
        val SUCCESS_COLOR: Color = Color.fromRGB(85, 217, 139)
        val WATER_COLOR: Color = Color.fromRGB(79, 195, 247)
        val EARTH_COLOR: Color = Color.fromRGB(184, 123, 72)
        val NIGHT_COLOR: Color = Color.fromRGB(139, 211, 255)
        val FROST_COLOR: Color = Color.fromRGB(128, 220, 255)
        val POINT_COLORS = mapOf(
            FarmPointKind.TOOL to TILL_COLOR,
            FarmPointKind.SEEDS to PLANT_COLOR,
            FarmPointKind.WATER to WATER_COLOR,
            FarmPointKind.ARCHERY to DANGER_COLOR,
            FarmPointKind.CRATES to AMBER_COLOR,
            FarmPointKind.RECEIVING to DELIVERY_COLOR,
            FarmPointKind.CART to AMBER_COLOR,
            FarmPointKind.CUSTOMER to SUCCESS_COLOR,
            FarmPointKind.TRAVEL to SUCCESS_COLOR,
            FarmPointKind.HIVE to AMBER_COLOR,
            FarmPointKind.IRRIGATION to WATER_COLOR,
            FarmPointKind.COVERS to Color.fromRGB(154, 140, 255),
            FarmPointKind.SCARECROWS to DANGER_COLOR,
            FarmPointKind.PEN to SUCCESS_COLOR,
            FarmPointKind.PERK_VENDOR to AMBER_COLOR,
            FarmPointKind.PROCESSING to AMBER_COLOR,
            FarmPointKind.PROCESSING_INPUT to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_INPUT_2 to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_INPUT_3 to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_INPUT_4 to Color.fromRGB(91, 184, 255),
            FarmPointKind.PROCESSING_OUTPUT to SUCCESS_COLOR,
            FarmPointKind.FIRE_EQUIPMENT to WATER_COLOR,
            FarmPointKind.FIREWOOD to FROST_COLOR,
        )
    }
}
