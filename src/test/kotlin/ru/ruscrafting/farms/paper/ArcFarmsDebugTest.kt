package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import ru.ruscrafting.farms.persistence.ArcFarmsPersistenceHealth

class ArcFarmsDebugTest : StringSpec({
    "storage timing distinguishes an unobserved request from a real sub-millisecond save" {
        val initial = ArcFarmsAdminStatus(true, 1, 2, ArcFarmsPersistenceHealth(1, 0, 0, 0, 0))
        initial.storageDiagnostics(false) shouldContain "storage_last_ms=unavailable storage_max_ms=unavailable"
        val measured = initial.copy(storage = ArcFarmsPersistenceHealth(0, 1, 1, 0, 91))
        measured.storageDiagnostics(true) shouldContain "storage_suspended=true storage_last_ms=0 storage_max_ms=91"
    }

    "debug trail is disabled by default and escapes multiline values" {
        val output = mutableListOf<String>()
        var enabled = false
        val debug = ArcFarmsDebug({ enabled }, output::add)

        debug.event("player break", "player" to "Alex", "text" to "hidden")
        output shouldBe emptyList()

        enabled = true
        debug.event("player break", "player" to "Alex", "text" to "line 1\nline \"2\"")
        output shouldBe listOf(
            "ARCFARMS_DEBUG event=player_break player=Alex text=\"line 1 line \\\"2\\\"\"",
        )
    }
})
