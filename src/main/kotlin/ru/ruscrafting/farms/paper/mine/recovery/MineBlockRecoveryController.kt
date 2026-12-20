package ru.ruscrafting.farms.paper.mine.recovery

import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.block.Block
import ru.ruscrafting.farms.domain.PendingMineBlock
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.RuntimeTaskSupervisor
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.worksite.RuntimeComponent
import ru.ruscrafting.farms.paper.worksite.WorksiteRestoreQueue
import ru.ruscrafting.farms.persistence.MineRecoveryJournal
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.logging.Level

internal enum class MineTemporaryEnsureResult { READY, PENDING, REJECTED }

/** Owns the unchanged V1 journal schema and converges only loaded due records. */
internal class MineBlockRecoveryController(
    private val journal: MineRecoveryJournal,
    private val access: WorksiteAccessPort,
    private val state: WorksiteStatePort,
    private val tasks: WorksiteTaskPort,
    private val clock: () -> Long,
) : RuntimeComponent {
    private val inFlightPositions = ConcurrentHashMap.newKeySet<String>()
    private val pendingResults = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    private val retiringRecords = ConcurrentHashMap.newKeySet<String>()
    private val unacknowledgedMiningRecords = ConcurrentHashMap.newKeySet<String>()
    private val admittedMiningBreaks = ConcurrentHashMap.newKeySet<String>()
    private val miningRestoreNotBefore = ConcurrentHashMap<String, Long>()
    private val queue = WorksiteRestoreQueue<String, PendingMineBlock>(
        keyOf = PendingMineBlock::positionKey,
        restoreAtOf = PendingMineBlock::restoreAt,
    )
    @Volatile private var closing = false
    @Volatile private var queueToken: RuntimeTaskSupervisor.Token? = null
    private var queueCapture: CompletableFuture<Unit>? = null
    private var knownJournalCount: Int? = null

    val pendingCount: Int get() = journal.pendingCount()

    fun records(zoneId: String): List<PendingMineBlock> = journal.recordsForZone(zoneId).toList()

    fun records(): List<PendingMineBlock> = journal.records()

    fun canStart(zoneId: String): Boolean = !journal.hasNonMiningRecords(zoneId)

    fun containsPosition(positionKey: String): Boolean =
        journal.containsPosition(positionKey) || positionKey in inFlightPositions

    /** Only this exact, acknowledged ordinary-mining intent may authorize a native break. */
    fun isPreparedMiningBreak(record: PendingMineBlock): Boolean =
        record.isOrdinaryMiningBreak() && record.positionKey !in inFlightPositions &&
            record.id !in retiringRecords && journal.recordAtPosition(record.positionKey) == record

    /** Lifecycle cancellation can finish the gameplay future before its storage write acknowledges. */
    fun isWritingMiningPreparation(record: PendingMineBlock): Boolean = record.id in unacknowledgedMiningRecords

    /** Synchronous event dispatch must retain its durable permission until Paper removes the block. */
    fun admitPreparedMiningBreak(record: PendingMineBlock): Boolean =
        isPreparedMiningBreak(record) && admittedMiningBreaks.add(record.id)

    fun isAdmittedMiningBreak(record: PendingMineBlock): Boolean =
        record.id in admittedMiningBreaks && isPreparedMiningBreak(record)

    fun cancelPreparedMiningBreak(record: PendingMineBlock) { admittedMiningBreaks.remove(record.id) }

    fun deferPreparedMiningRestore(record: PendingMineBlock, restoreAt: Long): Boolean {
        if (!isAdmittedMiningBreak(record)) return false
        // The V1 durable deadline remains crash recovery's fallback. Normal regeneration
        // starts at the accepted break, even when the intent was prepared beforehand.
        miningRestoreNotBefore[record.id] = maxOf(record.restoreAt, restoreAt)
        admittedMiningBreaks.remove(record.id)
        return true
    }

    /** The caller still owns an unused preparation; accepted breaks leave that collection first. */
    fun retireUnusedMiningPreparation(record: PendingMineBlock) {
        if (!miningRestoreNotBefore.containsKey(record.id) && record.id !in admittedMiningBreaks &&
            isPreparedMiningBreak(record)) retire(record, "unused-preparation")
    }

    /** Runs recovery-owned world/state work on the Paper thread while active. */
    fun runOnMain(task: () -> Unit): Boolean =
        !closing && tasks.runSync(tasks.lifecycleToken(), task)

    fun prepare(
        record: PendingMineBlock,
        block: Block,
        expectedOriginal: Material,
        stillValid: () -> Boolean = { true },
        mutation: () -> Unit,
    ): CompletableFuture<Boolean> {
        if (!inFlightPositions.add(record.positionKey)) {
            state.log(Level.INFO, "Mine recovery prepare rejected reason=position_in_flight zone=${record.zoneId} " +
                "record=${record.id} position=${record.positionKey} expected=$expectedOriginal actual=${block.type}")
            return CompletableFuture.completedFuture(false)
        }
        if (journal.containsPosition(record.positionKey)) {
            inFlightPositions.remove(record.positionKey)
            state.log(Level.INFO, "Mine recovery prepare rejected reason=position_journaled zone=${record.zoneId} " +
                "record=${record.id} position=${record.positionKey} expected=$expectedOriginal actual=${block.type}")
            return CompletableFuture.completedFuture(false)
        }
        val token = tasks.lifecycleToken()
        val result = CompletableFuture<Boolean>()
        pendingResults[record.positionKey] = result
        journal.prepare(record).whenComplete { _, failure ->
            if (failure != null) {
                completeFailureOnMain(token, listOf(record.positionKey), result, failure)
                return@whenComplete
            }
            if (!tasks.runSync(token) {
                    // The journal is durable before the world mutation. Keep
                    // queue mutation on the sync path so callbacks cannot
                    // race the regular recovery tick.
                    queue.schedule(record)
                    knownJournalCount = journal.pendingCount()
                    try {
                        val actual = block.type
                        val rejection = when {
                            actual != expectedOriginal -> "block_changed"
                            !access.isOperational() -> "runtime_not_operational"
                            !stillValid() -> "validation_failed"
                            else -> null
                        }
                        if (rejection != null) {
                            state.log(Level.INFO, "Mine recovery mutation rejected reason=$rejection zone=${record.zoneId} " +
                                "record=${record.id} position=${record.positionKey} expected=$expectedOriginal actual=$actual " +
                                "temporary=${record.temporaryMaterial} next=${record.nextMaterial}")
                            retire(record, "stale")
                            result.complete(false)
                        } else {
                            mutation()
                            result.complete(true)
                        }
                    } catch (mutationFailure: Throwable) {
                        state.log(Level.SEVERE, "Mine recovery mutation failed zone=${record.zoneId} record=${record.id} " +
                            "position=${record.positionKey} expected=$expectedOriginal actual=${block.type}", mutationFailure)
                        result.completeExceptionally(mutationFailure)
                    } finally {
                        release(record.positionKey, result)
                    }
                }
            ) {
                release(record.positionKey, result)
                state.log(Level.INFO, "Mine recovery mutation rejected reason=lifecycle_token_inactive zone=${record.zoneId} " +
                    "record=${record.id} position=${record.positionKey} expected=$expectedOriginal")
                retire(record, "stale")
                result.complete(false)
            }
        }
        return result
    }

    fun prepareAll(mutations: List<MineBlockMutation>): CompletableFuture<Boolean> {
        if (mutations.isEmpty()) return CompletableFuture.completedFuture(true)
        require(mutations.map { it.record.positionKey }.distinct().size == mutations.size) {
            "Mine recovery batch contains duplicate positions"
        }
        val acquired = mutableListOf<String>()
        mutations.forEach { mutation ->
            val key = mutation.record.positionKey
            if (!inFlightPositions.add(key)) {
                acquired.forEach(inFlightPositions::remove)
                state.log(Level.INFO, "Mine recovery batch rejected reason=position_busy zone=${mutation.record.zoneId} " +
                    "record=${mutation.record.id} position=$key")
                return CompletableFuture.completedFuture(false)
            }
            if (journal.containsPosition(key)) {
                inFlightPositions.remove(key)
                acquired.forEach(inFlightPositions::remove)
                state.log(Level.INFO, "Mine recovery batch rejected reason=position_journaled zone=${mutation.record.zoneId} " +
                    "record=${mutation.record.id} position=$key")
                return CompletableFuture.completedFuture(false)
            }
            acquired += key
        }
        val token = tasks.lifecycleToken()
        val result = CompletableFuture<Boolean>()
        acquired.forEach { pendingResults[it] = result }
        val miningIds = mutations.map(MineBlockMutation::record).filter { it.isOrdinaryMiningBreak() }.map(PendingMineBlock::id)
        unacknowledgedMiningRecords.addAll(miningIds)
        journal.prepareAll(mutations.map(MineBlockMutation::record)).whenComplete { _, failure ->
            unacknowledgedMiningRecords.removeAll(miningIds.toSet())
            if (failure != null) {
                completeFailureOnMain(token, acquired, result, failure)
                return@whenComplete
            }
            if (!tasks.runSync(token) {
                    mutations.forEach { queue.schedule(it.record) }
                    knownJournalCount = journal.pendingCount()
                    val invalid = mutations.firstOrNull { mutation ->
                        !mutation.block.world.isChunkLoaded(mutation.block.x shr 4, mutation.block.z shr 4) ||
                            mutation.block.type != mutation.expectedOriginal || !access.isOperational() || !mutation.stillValid()
                    }
                    if (invalid != null) {
                        val actual = if (invalid.block.world.isChunkLoaded(invalid.block.x shr 4, invalid.block.z shr 4))
                            invalid.block.type.name else "unloaded"
                        state.log(Level.INFO, "Mine recovery batch mutation rejected reason=validation_failed " +
                            "zone=${invalid.record.zoneId} record=${invalid.record.id} position=${invalid.record.positionKey} " +
                            "expected=${invalid.expectedOriginal} actual=$actual")
                        mutations.forEach { retire(it.record, "stale-batch") }
                        result.complete(false)
                    } else {
                        try {
                            mutations.forEach { it.mutation() }
                            result.complete(true)
                        } catch (mutationFailure: Throwable) {
                            state.log(Level.SEVERE, "Mine recovery batch mutation failed zone=${mutations.first().record.zoneId} " +
                                "records=${mutations.size}", mutationFailure)
                            result.completeExceptionally(mutationFailure)
                        }
                    }
                    releaseAll(acquired, result)
                }) {
                releaseAll(acquired, result)
                mutations.forEach { retire(it.record, "stale-batch") }
                result.complete(false)
            }
        }
        return result
    }

    fun processDue(now: Long = clock(), budget: Int = 128): Int {
        require(budget in 1..262_144)
        ensureQueue()
        var processed = 0
        val due = queue.pollDue(now, budget)
        due.forEach { queued ->
            if (queued.positionKey in inFlightPositions) {
                retry(queued, now)
                return@forEach
            }
            val persisted = journal.record(queued.id)
            if (persisted == null) return@forEach
            if (persisted.positionKey != queued.positionKey) {
                // An id may be reused after a successful retirement. Do not
                // apply an old queued position to the new journal record.
                queue.schedule(persisted)
                return@forEach
            }
            if (persisted.id in admittedMiningBreaks) {
                retry(persisted, now)
                return@forEach
            }
            val notBefore = miningRestoreNotBefore[persisted.id]
            if (notBefore != null && now < notBefore) {
                queue.schedule(persisted.copy(restoreAt = notBefore))
                return@forEach
            }
            miningRestoreNotBefore.remove(persisted.id)
            val record = persisted.copy(restoreAt = queued.restoreAt)
            val world = Bukkit.getWorld(record.world)
            if (world == null) {
                retry(record, now)
                return@forEach
            }
            if (!world.isChunkLoaded(record.x shr 4, record.z shr 4)) {
                retry(record, now)
                return@forEach
            }
            val temporary = material(record.temporaryMaterial, record)
            val next = material(record.nextMaterial, record)
            if (temporary == null || next == null) {
                retry(record, now)
                return@forEach
            }
            val block = world.getBlockAt(record.x, record.y, record.z)
            try {
                val before = block.type
                if (before != temporary) {
                    state.log(Level.INFO, "Mine recovery due skipped reason=block_changed zone=${record.zoneId} record=${record.id} " +
                        "position=${record.positionKey} expected=$temporary before=$before next=$next")
                    retire(record, "changed")
                    processed++
                } else if (world.players.none { player ->
                        player.location.distanceSquared(block.location.toCenterLocation()) <= RESTORE_PLAYER_RADIUS_SQUARED
                    }) {
                    block.setType(next, false)
                    state.log(Level.INFO, "Mine recovery due zone=${record.zoneId} record=${record.id} " +
                        "position=${record.positionKey} expected=$temporary before=$before next=$next changed=true " +
                        "restoreAt=${record.restoreAt} overdueMillis=${(now - record.restoreAt).coerceAtLeast(0)}")
                    retire(record, "restored")
                    processed++
                } else {
                    retry(record, now)
                }
            } catch (failure: Throwable) {
                retry(record, now)
                state.log(Level.WARNING, "Could not restore mine block ${record.id}", failure)
            }
        }
        knownJournalCount = journal.pendingCount()
        return processed
    }

    fun restoreNow(block: Block): CompletableFuture<Boolean> {
        val positionKey = "${block.world.name}:${block.x}:${block.y}:${block.z}"
        val record = journal.recordAtPosition(positionKey)
            ?: return CompletableFuture.completedFuture(false)
        if (record.id in admittedMiningBreaks) return CompletableFuture.completedFuture(false)
        val temporary = material(record.temporaryMaterial, record)
            ?: return CompletableFuture.completedFuture(false)
        val next = material(record.nextMaterial, record) ?: return CompletableFuture.completedFuture(false)
        val before = block.type
        val changed = before == temporary
        if (changed) block.setType(next, false)
        state.log(Level.INFO, "Mine recovery forced zone=${record.zoneId} record=${record.id} " +
            "position=${record.positionKey} expected=$temporary before=$before next=$next changed=$changed")
        retire(record, "restored-now")
        return CompletableFuture.completedFuture(true)
    }

    /** Unloaded incident blocks stay journaled and join the normal bounded retry queue. */
    fun requestRestore(record: PendingMineBlock) {
        ensureQueue()
        val world = Bukkit.getWorld(record.world)
        if (record.temporaryMaterial != Material.AIR.name && world != null && world.isChunkLoaded(record.x shr 4, record.z shr 4) &&
            record.positionKey !in inFlightPositions) {
            restoreNow(world.getBlockAt(record.x, record.y, record.z))
        } else if (!closing) {
            queue.schedule(record.copy(restoreAt = clock().coerceAtLeast(1L)))
        }
    }

    /** Replays a durable incident intent when a crash happened after journal commit but before world mutation. */
    fun ensureTemporaryResult(position: WorksitePosition, expectedTemporary: Material): MineTemporaryEnsureResult {
        // A freshly committed intent may still await its original main-thread callback.
        // Replaying it here would make that callback reject its own changed block and retire the journal.
        if ("${position.world}:${position.x}:${position.y}:${position.z}" in inFlightPositions) return MineTemporaryEnsureResult.PENDING
        val record = journal.recordAtPosition("${position.world}:${position.x}:${position.y}:${position.z}")
            ?: return MineTemporaryEnsureResult.REJECTED
        if (record.temporaryMaterial != expectedTemporary.name) return MineTemporaryEnsureResult.REJECTED
        val world = Bukkit.getWorld(position.world) ?: return MineTemporaryEnsureResult.PENDING
        if (!world.isChunkLoaded(position.x shr 4, position.z shr 4)) return MineTemporaryEnsureResult.PENDING
        val block = world.getBlockAt(position.x, position.y, position.z)
        val original = material(record.originalMaterial, record) ?: return MineTemporaryEnsureResult.REJECTED
        return when (block.type) {
            expectedTemporary -> MineTemporaryEnsureResult.READY
            original -> {
                block.setType(expectedTemporary, false)
                state.log(Level.INFO, "Mine recovery replayed durable incident mutation zone=${record.zoneId} " +
                    "record=${record.id} position=${record.positionKey} original=$original temporary=$expectedTemporary")
                MineTemporaryEnsureResult.READY
            }
            else -> {
                state.log(Level.WARNING, "Mine recovery retained conflicting incident mutation zone=${record.zoneId} " +
                    "record=${record.id} position=${record.positionKey} original=$original " +
                    "temporary=$expectedTemporary actual=${block.type}")
                MineTemporaryEnsureResult.REJECTED
            }
        }
    }

    fun ensureTemporary(position: WorksitePosition, expectedTemporary: Material): Boolean =
        ensureTemporaryResult(position, expectedTemporary) == MineTemporaryEnsureResult.READY

    override fun activateLoadedState() {
        ensureQueue()
        state.log(Level.INFO, "Mine recovery activated pending=${journal.pendingCount()}; restoration uses the shared tick budget")
    }

    override fun reconcileChunk(chunk: Chunk) {
        // The regular bounded recovery tick owns due work. Chunk callbacks only
        // refresh the queue cache; they must not scan the whole journal for one
        // newly loaded chunk.
        ensureQueue()
    }

    override fun beforeReload(reason: String) {
        cancelPending()
        admittedMiningBreaks.clear()
        // A healthy reload keeps the actual-break deadline; only process restart loses it.
        queue.clear()
        queueCapture?.cancel(false)
        queueCapture = null
        queueToken = null
        knownJournalCount = null
    }

    override fun cleanup(reason: String) {
        if (reason == "plugin_close") {
            // The supervisor is already stopped. Only drain work captured before shutdown.
            closing = true
            queueToken = null
        }
        state.log(Level.INFO, "Mine recovery cleanup started reason=$reason pending=${journal.pendingCount()} inFlight=${pendingResults.size}")
        cancelPending()
        // Keep the durable journal authoritative across shutdown. A bounded
        // pass may repair a few already-due loaded blocks, but shutdown must
        // not force a full-world restoration or scan tens of thousands of rows.
        val processed = processDue(clock(), CLEANUP_BUDGET)
        admittedMiningBreaks.clear()
        miningRestoreNotBefore.clear()
        queue.clear()
        queueCapture?.cancel(false)
        queueCapture = null
        queueToken = null
        knownJournalCount = null
        state.log(Level.INFO, "Mine recovery cleanup completed reason=$reason processed=$processed " +
            "remaining=${journal.pendingCount()}")
    }

    private fun cancelPending() {
        val cancelled = pendingResults.values.toList()
        pendingResults.clear()
        inFlightPositions.clear()
        cancelled.forEach { it.complete(false) }
    }

    private fun ensureQueue() {
        if (closing) return
        val count = journal.pendingCount()
        if (queueCapture?.isDone == false || queueToken != null && knownJournalCount == count) return
        val snapshot = journal.recordsView().iterator()
        val token = tasks.lifecycleToken()
        queueToken = token
        knownJournalCount = count
        queueCapture = tasks.capture(token, { true }) {
            if (snapshot.hasNext()) {
                val record = snapshot.next()
                if (journal.record(record.id) == record) queue.schedule(record)
            }
            !snapshot.hasNext()
        }
    }

    private fun retry(record: PendingMineBlock, now: Long) {
        queue.schedule(record.copy(restoreAt = retryAt(now)))
    }

    private fun retryAt(now: Long): Long = when {
        now >= Long.MAX_VALUE - RETRY_DELAY_MILLIS -> Long.MAX_VALUE
        now < 0L -> RETRY_DELAY_MILLIS
        else -> now + RETRY_DELAY_MILLIS
    }

    private fun release(positionKey: String, result: CompletableFuture<Boolean>) {
        pendingResults.remove(positionKey, result)
        inFlightPositions.remove(positionKey)
    }

    private fun releaseAll(positionKeys: Collection<String>, result: CompletableFuture<Boolean>) {
        positionKeys.forEach { release(it, result) }
    }

    /**
     * Journal writers complete on their own thread. Deliver the failure to
     * incident callbacks on the sync gate while the lifecycle is alive; after
     * disable, release bookkeeping and return false without invoking Bukkit.
     */
    private fun completeFailureOnMain(
        token: RuntimeTaskSupervisor.Token,
        positionKeys: Collection<String>,
        result: CompletableFuture<Boolean>,
        failure: Throwable,
    ) {
        val dispatched = runCatching {
            tasks.runSync(token) {
                releaseAll(positionKeys, result)
                result.completeExceptionally(failure)
            }
        }.getOrDefault(false)
        if (!dispatched) {
            releaseAll(positionKeys, result)
            result.complete(false)
        }
    }

    private fun retire(record: PendingMineBlock, reason: String) {
        if (record.id in admittedMiningBreaks) return
        if (!retiringRecords.add(record.id)) return
        miningRestoreNotBefore.remove(record.id)
        val retryToken = queueToken
        journal.remove(record.id).whenComplete { _, failure ->
            retiringRecords.remove(record.id)
            if (failure != null) {
                // A failed remove leaves the durable record intact. Never acquire a new scope on the writer thread.
                if (!closing && retryToken != null) {
                    val retry = record.copy(restoreAt = retryAt(clock()))
                    runCatching {
                        tasks.runSync(retryToken) { if (!closing) queue.schedule(retry) }
                    }.exceptionOrNull()?.let(failure::addSuppressed)
                }
                state.log(Level.SEVERE, "Could not retire $reason mine journal record ${record.id}", failure)
            } else {
                state.log(Level.INFO, "Mine recovery journal retired reason=$reason zone=${record.zoneId} " +
                    "record=${record.id} position=${record.positionKey}")
            }
        }
    }

    private fun material(name: String, record: PendingMineBlock): Material? =
        runCatching { MaterialRules.material(name) }.getOrNull().also { material ->
            if (material == null && access.allowInteraction("mine-journal-material:${record.id}", TimeUnit.MINUTES.toMillis(5))) {
                state.log(Level.SEVERE, "Mine journal record ${record.id} contains an unknown material and was retained for recovery")
            }
        }

    private fun PendingMineBlock.isOrdinaryMiningBreak(): Boolean =
        id.startsWith(MINING_RECORD_PREFIX) && temporaryMaterial == Material.AIR.name

    private companion object {
        const val MINING_RECORD_PREFIX = "mine:"
        const val RESTORE_PLAYER_RADIUS_BLOCKS = 12.0
        const val RESTORE_PLAYER_RADIUS_SQUARED = RESTORE_PLAYER_RADIUS_BLOCKS * RESTORE_PLAYER_RADIUS_BLOCKS
        const val RETRY_DELAY_MILLIS = 1_000L
        const val CLEANUP_BUDGET = 128
    }
}

internal data class MineBlockMutation(
    val record: PendingMineBlock,
    val block: Block,
    val expectedOriginal: Material,
    val stillValid: () -> Boolean = { true },
    val mutation: () -> Unit,
)
