package ru.ruscrafting.farms.paper

import java.util.concurrent.CompletableFuture

internal class ArcFarmsAmbiguousLiveReloadException(cause: Throwable) : IllegalStateException(
    "ArcFarms could not confirm the live-reload state write; the plugin must stop until the pending write is resolved",
    cause,
)

/**
 * Only replacement modules can wait for their own activation snapshot.
 * Cleanup and rollback must never receive that receipt.
 */
internal class ArcFarmsReloadWrites {
    private val receipt = CompletableFuture<Unit>()
    private var activating = false
    private var requested = false

    fun activate(action: () -> Unit) {
        activating = true
        try {
            action()
        } finally {
            activating = false
        }
    }

    fun request(): CompletableFuture<Unit> {
        requested = true
        return if (activating) receipt.copy()
        else CompletableFuture.failedFuture(IllegalStateException("ArcFarms persistence is suspended during reload"))
    }

    fun commit(changed: Boolean, save: () -> CompletableFuture<Unit>): CompletableFuture<Unit> {
        val write = if (requested || changed) save() else CompletableFuture.completedFuture(Unit)
        return write.whenComplete { _, failure ->
            if (failure == null) receipt.complete(Unit) else receipt.completeExceptionally(failure)
        }
    }

    fun abort(failure: Throwable) {
        receipt.completeExceptionally(failure)
    }
}
