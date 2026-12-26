package ru.ruscrafting.farms.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.util.UUID
import kotlin.math.abs

class FarmPollinationTest : FunSpec({
    val field = (0..30).flatMap { x -> (0..22).map { z -> FarmPlotPosition("farm", x, 64, z) } }
    val anchor = FarmPointPosition("farm", 1.5, 65.0, 1.5)
    val player = UUID.randomUUID()

    test("three separated hives leave all flowers accessible and share one pickup credit") {
        val targets = requireNotNull(FarmPollination.targets(anchor, field, field, 7, 42L, procedural = true))
        val hives = targets.filter { it.role == FarmCareRole.HIVE }
        val flowers = targets.filter { it.role == FarmCareRole.FLOWER_PATCH }
        hives shouldHaveSize 3
        flowers shouldHaveSize 7
        hives.first().position shouldBe anchor
        hives.forEach { hive ->
            val other = targets.filterNot { it == hive }
            other.none { abs(it.position.x - hive.position.x) < 2.1 && abs(it.position.z - hive.position.z) < 2.1 } shouldBe true
        }
        val start = FarmShiftEngine.startCare(FarmShiftState(phase = FarmPhase.HARVESTING), FarmCareType.POLLINATION, targets)
        start.state.careRequired() shouldBe 8
        var state = FarmShiftEngine.advanceCare(start.state, hives.last().id, player).state
        state.careProgress() shouldBe 1
        val refill = FarmShiftEngine.advanceCare(state, hives.first().id, player)
        refill.accepted shouldBe false
        refill.state shouldBe state
        flowers.forEach { flower ->
            state.phase shouldBe FarmPhase.CARE
            state = FarmShiftEngine.advanceCare(state, flower.id, player).state
        }
        state.phase shouldBe FarmPhase.HARVESTING
        state.contributors[player] shouldBe 8
    }

    test("an old single-hive shift keeps its flowers and one pickup when the supply point moves") {
        val previous = requireNotNull(FarmPollination.targets(anchor, field, field, 7, 13L, procedural = false))
            .map { if (it.id < 3) it.copy(progress = 1) else it }
        previous.count { it.role == FarmCareRole.HIVE } shouldBe 1
        val relocated = requireNotNull(FarmPollination.targets(anchor.copy(x = -3.5), field, field, 14, 33L, true, previous))
        val kept = FarmCarePlanner.preserveProgress(previous, relocated)
        kept.filter { it.role == FarmCareRole.HIVE } shouldHaveSize 3
        kept.filter { it.role == FarmCareRole.HIVE }.sumOf { it.progress } shouldBe 1
        kept.filter { it.role == FarmCareRole.FLOWER_PATCH }.map { it.position to it.progress } shouldBe
            previous.filter { it.role == FarmCareRole.FLOWER_PATCH }.map { it.position to it.progress }
        FarmCarePlanner.required(kept) shouldBe 8
    }

    test("removing a used hive preserves pickup credit and removing the last supply cannot strand players") {
        val targets = requireNotNull(FarmPollination.targets(anchor, field, field, 7, 42L, procedural = true))
        val hives = targets.filter { it.role == FarmCareRole.HIVE }
        val start = FarmShiftEngine.startCare(FarmShiftState(phase = FarmPhase.HARVESTING), FarmCareType.POLLINATION, targets)
        val state = FarmShiftEngine.advanceCare(start.state, hives.last().id, player).state
        fun plot(target: FarmCareTarget) = FarmPlotPosition("farm", target.position.x.toInt(), 64, target.position.z.toInt())
        val edited = FarmAdminEdit.removePlot(state, plot(hives.last())).state
        edited.phase shouldBe FarmPhase.CARE
        edited.careProgress() shouldBe 1
        edited.careRequired() shouldBe 8
        edited.contributors[player] shouldBe 1
        FarmShiftEngine.advanceCare(edited, hives.first().id, player).accepted shouldBe false
        val flower = targets.first { it.role == FarmCareRole.FLOWER_PATCH }
        FarmAdminEdit.removePlot(edited, plot(flower)).state.careRequired() shouldBe 7
        FarmAdminEdit.removePlots(edited, hives.mapTo(mutableSetOf(), ::plot)).state.phase shouldBe FarmPhase.HARVESTING
    }

    test("a narrow bed never creates a floating secondary hive or a flower inside a hive") {
        val strip = field.filter { it.z == 1 }
        val targets = requireNotNull(FarmPollination.targets(anchor, strip, strip, 7, 3L, procedural = true))
        targets.count { it.role == FarmCareRole.HIVE } shouldBe 1
        targets.filter { it.role == FarmCareRole.FLOWER_PATCH }.all { it.position.x > 3.5 } shouldBe true
        FarmPollination.targets(anchor, strip.take(2), strip, 1, 3L, true) shouldBe null
    }
})
