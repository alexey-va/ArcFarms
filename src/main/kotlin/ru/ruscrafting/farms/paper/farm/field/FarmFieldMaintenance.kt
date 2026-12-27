package ru.ruscrafting.farms.paper.farm.field

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Farmland
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmChannelOwnership
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmBlockPolicy
import ru.ruscrafting.farms.paper.FarmBlockRegistry
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.ManagedFarmBlockRecord
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.care.FarmDitchLayout
import ru.ruscrafting.farms.paper.farm.placement.FarmSurfacePolicy
import ru.ruscrafting.farms.paper.restoreTemporaryBlocksAsync
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.logging.Level

/** Flowing water can temporarily cover an owned drought bed. Never clear a replacement block. */
internal fun Block.isDroughtBed(crops: Set<String>): Boolean {
    val above = getRelative(BlockFace.UP).type
    return type in FARM_SOIL_TYPES && (above == Material.WATER || FarmBlockPolicy.isOpenBedContent(above, crops))
}

/** Coalesces periodic hydration/crop repair and keeps each native pass within the shared queue. */
internal class FarmFieldMaintenance(
    private val ledger: FarmBlockLedger,
    private val registry: FarmBlockRegistry,
    private val tasks: WorksiteTaskPort,
    private val access: WorksiteAccessPort,
    private val logging: WorksiteStatePort,
) {
    private class View(val state: FarmShiftState) {
        private val cropMaterials = HashMap<String, Material?>()

        /** Called on Paper only. A null entry remembers malformed data for this pass, without sharing BlockData. */
        fun expectedCrop(data: String?): Material? {
            if (data == null) return null
            if (data !in cropMaterials) {
                cropMaterials[data] = runCatching { Bukkit.createBlockData(data).material }.getOrNull()
            }
            return cropMaterials[data]
        }

        val preparation = state.preparationPatch.toHashSet()
        val disease = state.diseaseDamagedCrops.orEmpty().mapTo(hashSetOf()) { it.position }
        val pests = state.pestDamagedCrops.mapTo(hashSetOf()) { it.position }
        val special = state.specialDamagedCrops.mapTo(hashSetOf()) { it.position }
        val flowed = FarmChannelOwnership.flowedPlots(state)
        val channel = if (state.phase == FarmPhase.INCIDENT && state.incidentType == FarmIncidentType.CHANNELS)
            state.specialIncident?.points.orEmpty().mapTo(hashSetOf()) { it.channelSoil() } else emptySet()
        val moles = targets(FarmCareType.MOLES, FarmCareRole.MOLE_MOUND, -1)
        val ditches = if (state.phase == FarmPhase.CARE && state.careType == FarmCareType.DITCH_RESCUE)
            FarmDitchLayout.surfacePositions(state) else emptySet()

        private fun targets(type: FarmCareType, role: FarmCareRole, yOffset: Int): Set<FarmPlotPosition> =
            if (state.phase != FarmPhase.CARE || state.careType != type) emptySet() else state.careTargets.asSequence()
                .filter { it.role == role }.map { target -> FarmPlotPosition(target.position.world,
                    kotlin.math.floor(target.position.x).toInt(), kotlin.math.floor(target.position.y).toInt() + yOffset,
                    kotlin.math.floor(target.position.z).toInt()) }.toSet()

        fun controlled(position: FarmPlotPosition) = position in preparation || position in ditches ||
            position in state.droughtPlots || position in state.droughtDamagedPlots || position in pests ||
            position in disease || position in special
    }

    private val pending = mutableMapOf<String, CompletableFuture<Unit>>()
    private var epoch = 0L

    fun clear() {
        epoch++
        pending.values.forEach { it.completeExceptionally(CancellationException("Farm maintenance retired")) }
        pending.clear()
    }

    fun maintainAsync(runtime: FarmRuntime, activeWater: Boolean, irrigationDry: Set<FarmPlotPosition>,
        isCurrent: () -> Boolean): CompletableFuture<Unit> {
        val rules = runtime.settings
        pending[rules.id]?.let { return it }
        if (!isCurrent()) return CompletableFuture.failedFuture(CancellationException("Farm maintenance source changed"))
        val source = runtime.state
        if (source.preparationPatch.isNotEmpty() && !source.preparationReleased) return CompletableFuture.completedFuture(Unit)
        val region = runtime.region
        val world = region.world
        val worldName = world.name
        val indexed = registry.beds(rules.id)
        val crop = source.preparationCrop?.let(MaterialRules::material)
        val token = tasks.lifecycleToken()
        val expectedEpoch = epoch
        val result = CompletableFuture<Unit>()
        pending[rules.id] = result
        fun current() = epoch == expectedEpoch && pending[rules.id] === result && isCurrent() && runtime.state === source &&
            runtime.region === region && runtime.settings === rules
        // Future continuations may run on a worker even when the operation completed on Paper.
        fun <T> onPaper(operation: () -> CompletableFuture<T>): CompletableFuture<T> =
            tasks.callSync(token, operation).thenCompose { it }

        tasks.compute {
            View(source) to (indexed.asSequence() + source.preparationPatch.asSequence()).distinct()
                .filter { it.world == worldName }.groupBy { it.x shr 4 to (it.z shr 4) }.entries.iterator()
        }.thenCompose { (view, groups) -> onPaper {
            val removed = arrayListOf<FarmPlotPosition>()
            fun next(): CompletableFuture<Unit> {
                if (!current()) return CompletableFuture.failedFuture(CancellationException("Farm maintenance source changed"))
                if (!groups.hasNext()) return registry.removeBedsAsync(rules.id, removed, ::current)
                val (coordinate, positions) = groups.next()
                var loaded: org.bukkit.Chunk? = null
                return tasks.capture(token, ::current) {
                    if (world.isChunkLoaded(coordinate.first, coordinate.second)) loaded = world.getChunkAt(coordinate.first, coordinate.second)
                    true
                }.thenCompose {
                    val chunk = loaded ?: return@thenCompose CompletableFuture.completedFuture(Unit)
                    ledger.loadAsync(chunk, tasks, ::current).thenCompose { records -> onPaper {
                        val time = world.gameTime
                        tasks.compute {
                            val expired = positions.filter { position -> position !in view.ditches && records.blocks.record(position.x, position.y, position.z)
                                ?.temporaryRestoreAt?.let { it <= time } == true }
                            expired to expired.toHashSet()
                        }
                    } }.thenCompose { (expired, restored) -> onPaper {
                        val restore = if (expired.isEmpty()) CompletableFuture.completedFuture(Unit)
                        else ledger.restoreTemporaryBlocksAsync(chunk, expired, tasks, ::current).thenApply { Unit }
                        restore.thenCompose { onPaper { ledger.loadAsync(chunk, tasks, ::current) } }.thenApply { it to restored }
                    } }.thenCompose { (records, restored) -> onPaper {
                        val iterator = positions.iterator()
                        tasks.capture(token, { current() && chunk.isLoaded }) {
                            if (!iterator.hasNext()) return@capture true
                            val position = iterator.next()
                            // Legacy maintenance restores an expired terrain effect and stops
                            // handling that bed for this pass; hydration resumes next pass.
                            if (position in restored || position in runtime.pendingReplants) return@capture !iterator.hasNext()
                            if (maintainPosition(position, records.blocks.record(position.x, position.y, position.z), view,
                                    rules.crops, crop, activeWater, irrigationDry, restoreExpired = false)) removed += position
                            !iterator.hasNext()
                        }
                    } }
                }.thenCompose { onPaper(::next) }
            }
            next()
        } }.whenComplete { _, failure ->
            val delivered = tasks.runSync(token) {
                val owned = pending.remove(rules.id, result)
                if (failure == null) result.complete(Unit) else {
                    // A concurrent patch write may have finished by this callback. Keep the original outcome.
                    var cause = failure
                    while (cause is CompletionException && cause.cause != null) cause = cause.cause
                    if (cause is CancellationException) result.completeExceptionally(cause) else {
                        result.completeExceptionally(failure)
                        if (owned && access.allowInteraction("farm-maintenance:${rules.id}", 10_000))
                            logging.log(Level.WARNING, "Farm field maintenance will retry: ${rules.id}", failure)
                    }
                }
            }
            if (!delivered) result.completeExceptionally(CancellationException("Farm maintenance retired"))
        }
        return result
    }

    /** Small synchronous compatibility oracle; runtime maintenance uses maintainAsync. */
    fun maintain(runtime: FarmRuntime, activeWater: Boolean, irrigationDry: Set<FarmPlotPosition>) {
        val source = runtime.state
        if (source.preparationPatch.isNotEmpty() && !source.preparationReleased) return
        val view = View(source)
        val crop = source.preparationCrop?.let(MaterialRules::material)
        val removed = arrayListOf<FarmPlotPosition>()
        (registry.beds(runtime.settings.id) + source.preparationPatch).forEach { position ->
            if (position in runtime.pendingReplants) return@forEach
            val soil = position.block() ?: return@forEach
            if (maintainPosition(position, ledger.record(soil), view, runtime.settings.crops, crop, activeWater,
                    irrigationDry, restoreExpired = true)) removed += position
        }
        if (removed.isNotEmpty()) registry.removeBeds(runtime.settings.id, removed)
    }

    private fun maintainPosition(
        position: FarmPlotPosition, record: ManagedFarmBlockRecord?, view: View, crops: Set<String>, crop: Material?,
        activeWater: Boolean, irrigationDry: Set<FarmPlotPosition>, restoreExpired: Boolean,
    ): Boolean {
        if (position in view.ditches) return false
        val soil = position.block() ?: return false
        val source = view.state
        if (record?.temporaryMutation != null) {
            if (restoreExpired && soil.world.gameTime >= requireNotNull(record.temporaryRestoreAt))
                ledger.restoreTemporaryRemovals(listOf(soil), record.temporaryMutation)
            return false
        }
        if (position in view.flowed) {
            if (position in view.special && soil.type != Material.WATER && soil.isChannelBed()) {
                soil.setType(Material.WATER, false)
            }
            return false
        }
        // Keep intact plugs dry and leave unresolved damage to the recovery owner, even after the phase changes.
        if (position in view.channel || position in view.special || position in view.moles) return false
        val soilType = soil.type
        val indexedAbove = if (view.controlled(position)) null else soil.getRelative(BlockFace.UP).type
        if (indexedAbove != null && !FarmBlockPolicy.isRecoverableIndexedBed(soilType, indexedAbove, crops)) return true
        if (position in source.droughtPlots) {
            if (!soil.isDroughtBed(crops) || !FarmSurfacePolicy.isOutdoorBed(soil)) return false
            if (soil.type != Material.DIRT) soil.setType(Material.DIRT, false)
            val above = soil.getRelative(BlockFace.UP)
            if (!above.type.isAir && (above.type != Material.WATER || !activeWater)) above.setType(Material.AIR, false)
            return false
        }
        if (position in source.droughtDamagedPlots || position in irrigationDry || position in view.disease) return false
        if (record?.indexed == true && indexedAbove != null) {
            val changed = wet(soil, soilType)
            val expected = view.expectedCrop(record.activeCropData)
            if (expected != null) {
                val actual = if (changed) soil.getRelative(BlockFace.UP).type else indexedAbove
                if (actual.isAir || actual == Material.WATER || actual.name in crops && actual != expected)
                    ledger.restoreActiveCrop(soil, record)
            }
        } else {
            val awaitingMachine = source.phase == FarmPhase.CARE && source.careType == FarmCareType.SEEDER
            val tilled = position in source.tilledPlots
            if ((source.phase == FarmPhase.PREPARATION || awaitingMachine) && position in view.preparation && !tilled) {
                if (soilType != Material.DIRT) soil.setType(Material.DIRT, false)
            } else if (tilled || soilType == Material.FARMLAND) wet(soil, soilType)
        }
        if (source.phase == FarmPhase.INCIDENT) {
            val above = soil.getRelative(BlockFace.UP)
            if (above.type == Material.WATER && !activeWater) above.setType(Material.AIR, false)
            return false
        }
        if (position in source.plantedPlots) {
            val above = soil.getRelative(BlockFace.UP)
            var actual = above.type
            if (actual == Material.WATER && !activeWater) {
                above.setType(Material.AIR, false)
                actual = above.type
            }
            // Only a missing snapshot permits the preparation fallback. The ledger cannot restore malformed data.
            val saved = record?.activeCropData
            val expected = if (saved == null) crop else view.expectedCrop(saved)
            if (expected != null && (actual.isAir || actual != expected)) {
                if (record == null) above.setBlockData(expected.createBlockData(), false) else ledger.restoreActiveCrop(soil, record)
            }
        }
        return false
    }

    /** A soil write invalidates the previously observed crop above it. */
    private fun wet(block: Block, type: Material): Boolean {
        val converted = type != Material.FARMLAND
        if (converted) block.setType(Material.FARMLAND, false)
        val farmland = (block.blockData as? Farmland) ?: (Material.FARMLAND.createBlockData() as Farmland)
        if (farmland.moisture == farmland.maximumMoisture) return converted
        farmland.moisture = farmland.maximumMoisture
        block.setBlockData(farmland, false)
        return true
    }
}
