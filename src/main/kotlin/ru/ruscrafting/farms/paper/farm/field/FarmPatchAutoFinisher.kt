package ru.ruscrafting.farms.paper.farm.field

import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Farmland
import ru.ruscrafting.farms.config.FarmZoneSettings
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.ActivityRegion
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.ManagedFarmBlockRecord
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.captureBlocksAsync
import ru.ruscrafting.farms.paper.worksite.WorksiteChunkCoordinate
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture

/** Applies the tolerated field remainder gradually after the player-visible quota has completed. */
internal class FarmPatchAutoFinisher(
    private val ledger: FarmBlockLedger,
    private val debug: ArcFarmsDebug,
    private val tasks: WorksiteTaskPort,
) {
    private val completedActions = mutableSetOf<ActionKey>()
    private val pending = mutableMapOf<String, CompletableFuture<Int>>()
    private val retries = mutableMapOf<String, UnloadedPatch>()
    private var epoch = 0L

    fun clear() {
        epoch++
        pending.values.forEach { it.completeExceptionally(CancellationException("Farm auto-finish retired")) }
        pending.clear()
        retries.clear()
        completedActions.clear()
    }

    fun isPending(zoneId: String) = zoneId in pending

    /** Probe one missing chunk per restore tick. Waiting is not a write lock on the loaded field. */
    fun waitingForChunk(runtime: FarmRuntime): Boolean {
        val retry = retries[runtime.settings.id] ?: return false
        if (!retry.matches(runtime)) return false
        val group = retry.groups[retry.cursor]
        retry.cursor = (retry.cursor + 1) % retry.groups.size
        return !runtime.region.world.isChunkLoaded(group.x, group.z)
    }

    fun processAsync(runtime: FarmRuntime, limit: Int): CompletableFuture<Int> {
        require(limit >= 1)
        val rules = runtime.settings
        pending[rules.id]?.let { return it }
        val source = runtime.state
        val retry = retries.remove(rules.id)
        if (!source.preparationReleased || source.preparationPatch.isEmpty()) return CompletableFuture.completedFuture(0)
        val action = action(source) ?: return CompletableFuture.completedFuture(0)
        val key = ActionKey(rules.id, source.sequence, action)
        completedActions.removeIf { it.zoneId == rules.id && it.sequence != source.sequence }
        if (key in completedActions) return CompletableFuture.completedFuture(0)
        val region = runtime.region
        val world = region.world
        val worldName = world.name
        val crop = source.preparationCrop?.let(MaterialRules::material)
        val token = tasks.lifecycleToken()
        val expectedEpoch = epoch
        val result = CompletableFuture<Int>()
        pending[rules.id] = result
        var checked = 0
        var processed = 0
        val unloaded = linkedMapOf<WorksiteChunkCoordinate, ChunkBeds>()
        val wholePatch = limit >= source.preparationPatch.size
        fun current() = epoch == expectedEpoch && pending[rules.id] === result && runtime.state === source &&
            runtime.settings === rules && runtime.region === region
        val plan = if (wholePatch && retry?.wholePatch == true && retry.matches(runtime)) {
            CompletableFuture.completedFuture(retry.groups)
        } else {
            tasks.compute { chunkBeds(source.preparationPatch, worldName, wholePatch) }
        }
        plan.thenCompose { groups ->
            tasks.callSync(token) {
                fun processChunk(group: ChunkBeds): CompletableFuture<Unit> {
                    if (!current()) return CompletableFuture.failedFuture(CancellationException("Farm auto-finish source changed"))
                    var loaded: Chunk? = null
                    return tasks.capture(token, ::current) {
                        if (world.isChunkLoaded(group.x, group.z)) loaded = world.getChunkAt(group.x, group.z)
                        true
                    }.thenCompose {
                        val chunk = loaded ?: run {
                            unloaded.putIfAbsent(WorksiteChunkCoordinate(group.x, group.z), group)
                            return@thenCompose CompletableFuture.completedFuture(Unit)
                        }
                        ledger.loadAsync(chunk, tasks, ::current).thenCompose { records ->
                            val iterator = group.positions.iterator()
                            val selected = arrayListOf<FarmPlotPosition>()
                            tasks.capture(token, { current() && chunk.isLoaded }) {
                                if (!iterator.hasNext() || processed + selected.size >= limit) return@capture true
                                val position = iterator.next()
                                checked++
                                val soil = world.getBlockAt(position.x, position.y, position.z)
                                if (action.needsMutation(soil, crop) { records.blocks.record(position.x, position.y, position.z) }) {
                                    selected += position
                                }
                                !iterator.hasNext() || processed + selected.size >= limit
                            }.thenCompose {
                                if (selected.isEmpty()) return@thenCompose CompletableFuture.completedFuture(Unit)
                                ledger.captureBlocksAsync(chunk, selected, rules.id, false, tasks, ::current).thenCompose { captured ->
                                    val beds = captured.iterator()
                                    tasks.capture(token, { current() && chunk.isLoaded }) {
                                        if (!beds.hasNext()) return@capture true
                                        val bed = beds.next()
                                        val soil = world.getBlockAt(bed.position.x, bed.position.y, bed.position.z)
                                        if (soil.blockData.asString != bed.soilData || soil.getRelative(BlockFace.UP).blockData.asString != bed.cropData)
                                            throw CancellationException("Farm auto-finish bed changed after journal capture")
                                        action.mutate(soil, crop, ledger, bed.record)
                                        processed++
                                        !beds.hasNext()
                                    }.thenCompose {
                                        if (action != Action.PLANT) CompletableFuture.completedFuture(Unit)
                                        else ledger.captureBlocksAsync(chunk, selected, rules.id, true, tasks, ::current).thenApply { Unit }
                                    }
                                }
                            }
                        }
                    }
                }
                if (wholePatch) {
                    CompletableFuture.allOf(*Array(groups.size) { processChunk(groups[it]) }).thenApply { Unit }
                } else {
                    val iterator = groups.iterator()
                    fun next(): CompletableFuture<Unit> {
                        if (!iterator.hasNext() || processed >= limit) return CompletableFuture.completedFuture(Unit)
                        return processChunk(iterator.next()).thenCompose { next() }
                    }
                    next()
                }
            }.thenCompose { it }
        }.whenComplete { _, failure ->
            val delivered = tasks.runSync(token) {
                if (pending[rules.id] !== result) return@runSync
                val stillCurrent = current()
                pending.remove(rules.id, result)
                if (failure != null) result.completeExceptionally(failure)
                else if (!stillCurrent) result.completeExceptionally(CancellationException("Farm auto-finish source changed"))
                else {
                    val scannedAll = wholePatch || processed < limit
                    val complete = unloaded.isEmpty() && scannedAll
                    if (complete) completedActions += key
                    // A partial quota retries in original patch order. Its missing chunks are probes only.
                    if (scannedAll && unloaded.isNotEmpty()) {
                        retries[rules.id] = UnloadedPatch(source, rules, region, unloaded.values.toList(), wholePatch)
                    }
                    debug.event("farm_patch_auto_finish", "zone" to rules.id, "sequence" to source.sequence,
                        "action" to action.name.lowercase(), "checked" to checked, "processed" to processed, "complete" to complete)
                    result.complete(processed)
                }
            }
            if (!delivered) result.completeExceptionally(CancellationException("Farm auto-finish retired"))
        }
        return result
    }

    fun hasPending(runtime: FarmRuntime, source: FarmShiftState = runtime.state): Boolean {
        val zone = runtime.settings.id
        val planted = plantedAction(source)
        // A partial seeder can still require TILL in this same shift.
        if (planted != null && !needsTilling(source) && ActionKey(zone, source.sequence, planted) in completedActions) {
            return false
        }
        val action = action(source) ?: return false
        return ActionKey(zone, source.sequence, action) !in completedActions
    }

    fun process(runtime: FarmRuntime, limit: Int): Int {
        require(limit >= 1) { "Farm patch auto-finish limit must be positive" }
        if (!runtime.state.preparationReleased || runtime.state.preparationPatch.isEmpty()) return 0
        val action = action(runtime.state) ?: return 0
        val key = ActionKey(runtime.settings.id, runtime.state.sequence, action)
        completedActions.removeIf { it.zoneId == runtime.settings.id && it.sequence != runtime.state.sequence }
        if (key in completedActions) return 0
        val crop = runtime.state.preparationCrop?.let(MaterialRules::material)
        val selected = mutableListOf<Block>()
        for (position in runtime.state.preparationPatch) {
            if (selected.size >= limit) break
            val soil = position.block() ?: continue
            if (action.needsMutation(soil, crop) { ledger.record(soil) }) selected += soil
        }
        if (selected.isNotEmpty()) {
            ledger.captureAll(selected, runtime.settings.id)
            selected.forEach { soil -> action.mutate(soil, crop, ledger) }
            if (action == Action.PLANT) ledger.updateActiveCrops(selected)
        }
        val complete = selected.size < limit
        if (complete) completedActions += key
        debug.event(
            "farm_patch_auto_finish",
            "zone" to runtime.settings.id,
            "sequence" to runtime.state.sequence,
            "action" to action.name.lowercase(),
            "processed" to selected.size,
            "complete" to complete,
        )
        return selected.size
    }

    private fun chunkBeds(patch: List<FarmPlotPosition>, world: String, wholePatch: Boolean): List<ChunkBeds> {
        val groups = arrayListOf<ChunkBeds>()
        val byChunk = if (wholePatch) hashMapOf<WorksiteChunkCoordinate, ChunkBeds>() else null
        var group: ChunkBeds? = null
        for (position in patch) {
            if (position.world != world) continue
            val x = position.x shr 4
            val z = position.z shr 4
            // A quota uses consecutive chunk runs so alternating chunks keep the patch order.
            if (group == null || group.x != x || group.z != z) {
                group = byChunk?.getOrPut(WorksiteChunkCoordinate(x, z)) { ChunkBeds(x, z).also(groups::add) }
                    ?: ChunkBeds(x, z).also(groups::add)
            }
            group.positions += position
        }
        return groups
    }

    private class ChunkBeds(val x: Int, val z: Int, val positions: MutableList<FarmPlotPosition> = arrayListOf())

    private class UnloadedPatch(
        val source: FarmShiftState,
        val settings: FarmZoneSettings,
        val region: ActivityRegion,
        val groups: List<ChunkBeds>,
        val wholePatch: Boolean,
    ) {
        var cursor = 0
        fun matches(runtime: FarmRuntime) =
            source === runtime.state && settings === runtime.settings && region === runtime.region
    }

    private data class ActionKey(val zoneId: String, val sequence: Long, val action: Action)

    private fun action(source: FarmShiftState): Action? {
        val planted = plantedAction(source)
        if (planted != null && source.patchFullyPlanted()) return planted
        return if (needsTilling(source)) Action.TILL else null
    }

    private fun plantedAction(source: FarmShiftState): Action? = when {
        source.mechanizedPreparation -> Action.RESTORE_RECORDED_CROP
        source.phase == FarmPhase.HARVESTING || source.phase == FarmPhase.CARE -> Action.PLANT
        else -> null
    }

    private fun needsTilling(source: FarmShiftState): Boolean = source.phase == FarmPhase.PLANTING ||
        (source.phase == FarmPhase.CARE && source.careType == FarmCareType.SEEDER &&
            source.seederStage == FarmSeederStage.PLANTING)

    private enum class Action {
        TILL,
        PLANT,
        RESTORE_RECORDED_CROP;

        inline fun needsMutation(
            soil: Block,
            crop: Material?,
            record: () -> ManagedFarmBlockRecord?,
        ): Boolean = when (this) {
            TILL -> soil.type != Material.FARMLAND
            PLANT -> crop != null && soil.getRelative(BlockFace.UP).let { above ->
                (above.type.isAir || above.type == crop) && (soil.type != Material.FARMLAND || above.type != crop)
            }
            RESTORE_RECORDED_CROP -> record()?.activeCropData?.let { activeCrop ->
                soil.type != Material.FARMLAND || soil.getRelative(BlockFace.UP).blockData.asString != activeCrop
            } == true
        }

        fun mutate(soil: Block, crop: Material?, ledger: FarmBlockLedger,
            record: ManagedFarmBlockRecord? = null) {
            if (soil.type != Material.FARMLAND) soil.setType(Material.FARMLAND, false)
            val farmland = (soil.blockData as? Farmland) ?: (Material.FARMLAND.createBlockData() as Farmland)
            farmland.moisture = farmland.maximumMoisture
            soil.setBlockData(farmland, false)
            when (this) {
                PLANT -> soil.getRelative(BlockFace.UP)
                    .setBlockData(requireNotNull(crop).createBlockData(), false)
                RESTORE_RECORDED_CROP -> if (record == null) ledger.restoreActiveCrop(soil) else ledger.restoreActiveCrop(soil, record)
                TILL -> Unit
            }
        }
    }
}
