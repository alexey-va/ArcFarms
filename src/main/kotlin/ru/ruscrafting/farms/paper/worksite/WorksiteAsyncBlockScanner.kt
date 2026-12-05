package ru.ruscrafting.farms.paper.worksite

import org.bukkit.Chunk
import org.bukkit.World
import ru.arc.paper.chunk.PaperChunkSnapshotCapture

/** Captures native chunks through the runtime's aggregate budget, then plans detached values. */
internal class WorksiteAsyncBlockScanner(private val tasks: WorksiteTaskPort) {
    fun <T> submit(
        world: World,
        chunkCoordinates: Collection<WorksiteChunkCoordinate>,
        stillValid: () -> Boolean,
        plan: (WorksiteBlockSnapshot) -> T,
        complete: (Result<T>) -> Unit,
    ): Boolean {
        return submit(world, { chunkCoordinates }, stillValid, plan, complete)
    }

    /** Coordinate geometry is detached too; callers must capture native names/bounds before supplying it. */
    fun <T> submit(
        world: World,
        chunkCoordinates: () -> Collection<WorksiteChunkCoordinate>,
        stillValid: () -> Boolean,
        plan: (WorksiteBlockSnapshot) -> T,
        complete: (Result<T>) -> Unit,
    ): Boolean {
        val token = tasks.lifecycleToken()
        val worldName = world.name
        val minimumHeight = world.minHeight
        val maximumHeight = world.maxHeight
        return tasks.runAsync(token) {
            val keys = runCatching {
                val ordered = chunkCoordinates().distinct().sortedWith(compareBy(WorksiteChunkCoordinate::x, WorksiteChunkCoordinate::z))
                LongArray(ordered.size) { index ->
                    val coordinate = ordered[index]
                    Chunk.getChunkKey(coordinate.x, coordinate.z)
                }
            }
            tasks.runSync(token) {
                if (!stillValid()) return@runSync
                val coordinates = keys.getOrElse { failure ->
                    complete(Result.failure(failure))
                    return@runSync
                }
                val capture = PaperChunkSnapshotCapture(world, coordinates)
                val capturing = runCatching { tasks.capture(token, stillValid, capture::step) }.getOrElse { failure ->
                    complete(Result.failure(failure))
                    return@runSync
                }
                capturing.whenComplete { _, failure ->
                    if (failure != null) {
                        tasks.runSync(token) { if (stillValid()) complete(Result.failure(failure)) }
                    } else {
                        if (!stillValid()) return@whenComplete
                        val snapshot = WorksiteBlockSnapshot(worldName, minimumHeight, maximumHeight, capture.snapshots())
                        if (!tasks.runAsync(token) {
                            val result = runCatching { plan(snapshot) }
                            tasks.runSync(token) { if (stillValid()) complete(result) }
                        }) {
                            complete(Result.failure(IllegalStateException("Could not schedule worksite snapshot planning")))
                        }
                    }
                }
            }
        }
    }
}
