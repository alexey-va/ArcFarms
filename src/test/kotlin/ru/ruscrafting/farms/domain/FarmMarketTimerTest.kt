package ru.ruscrafting.farms.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class FarmMarketTimerTest : FunSpec({
    test("rush delivery duration scales with quota and stays inside configured bounds") {
        FarmMarketTimer.durationMillis(8, 45, 3.0, 120, 300) shouldBe 120_000
        FarmMarketTimer.durationMillis(32, 45, 3.0, 120, 300) shouldBe 141_000
        FarmMarketTimer.durationMillis(128, 45, 3.0, 120, 300) shouldBe 300_000
        FarmMarketTimer.durationMillis(256, 30, 0.3, 90, 180) shouldBe 107_000
    }

    test("remaining seconds rounds up so the display never reaches zero early") {
        FarmMarketTimer.remainingSeconds(deadlineAt = 141_000, now = 0) shouldBe 141
        FarmMarketTimer.remainingSeconds(deadlineAt = 141_000, now = 140_001) shouldBe 1
        FarmMarketTimer.remainingSeconds(deadlineAt = 141_000, now = 141_000) shouldBe 0
    }

    val player = UUID(0, 7)
    val bed = FarmPlotPosition("world", 1, 63, 1)
    val order = FarmOrder("order", mapOf("WHEAT" to 10))
    val rules = FarmRules(listOf(10, 20), 1, 1_000L)
    val harvesting = FarmShiftState(phase = FarmPhase.HARVESTING, sequence = 2L,
        orderId = order.id, progress = mapOf("WHEAT" to 0))
    val triggered = FarmShiftEngine.harvest(harvesting, order, rules, "WHEAT", player, 500L, FarmIncidentType.MARKET)
    val offer = FarmMarketTimer.start(FarmSpecialIncidentState(plots = listOf(bed), crop = "WHEAT"), 500L, 10_000L)
    val pending = FarmSpecialIncidentEngine.initialize(triggered.state, FarmIncidentType.MARKET, offer, 2).state

    test("skipping an offer does not emit a successful rescue") {
        val skipped = FarmSpecialIncidentEngine.declineMarket(pending)
        skipped.accepted shouldBe true
        skipped.state.phase shouldBe FarmPhase.HARVESTING
        skipped.state.rewardMoneyBonusPercent shouldBe 0
        skipped.events.isEmpty() shouldBe true
    }

    test("an unanswered offer expires once, resumes the main crop and advances to the next scheduled event") {
        offer.marketDeadlineAt shouldBe 0L
        FarmSpecialIncidentEngine.expireMarket(pending, 10_499L).accepted shouldBe false
        FarmSpecialIncidentEngine.acceptMarket(pending, 10_500L, 10_000L).accepted shouldBe false

        val expired = FarmSpecialIncidentEngine.expireMarket(pending, 10_500L)
        expired.events shouldBe listOf(FarmShiftEvent.MARKET_EXPIRED)
        expired.contribution shouldBe 0
        expired.state.contributors shouldBe pending.contributors
        expired.state.rewardMoneyBonusPercent shouldBe 0
        expired.state.specialIncident shouldBe null
        expired.state.incidentsResolved shouldBe 1
        expired.state.phase shouldBe FarmPhase.HARVESTING
        expired.state.progress shouldBe mapOf("WHEAT" to 1)
        FarmSpecialIncidentEngine.expireMarket(expired.state, 20_000L).accepted shouldBe false
        val next = FarmShiftEngine.harvest(expired.state, order, rules, "WHEAT", player, 20_001L, FarmIncidentType.DROUGHT)
        next.state.incidentType shouldBe FarmIncidentType.DROUGHT
        next.state.specialIncident shouldBe null
    }

    test("accepting at the last millisecond gives a fresh harvest window and expiry cannot leak into a new shift") {
        val accepted = FarmSpecialIncidentEngine.acceptMarket(pending, 10_499L, 10_000L).state
        accepted.specialIncident?.marketOfferDeadlineAt shouldBe 0L
        accepted.specialIncident?.marketDeadlineAt shouldBe 20_499L
        val partial = FarmSpecialIncidentEngine.harvestSpecialCrop(
            accepted, FarmIncidentType.MARKET, FarmCropDamage(bed, "WHEAT"), player, marketBonusPercent = 25,
        ).state
        partial.incidentProgress shouldBe 1
        FarmSpecialIncidentEngine.expireMarket(partial, 20_498L).accepted shouldBe false
        val expired = FarmSpecialIncidentEngine.expireMarket(partial, 20_499L)
        expired.events shouldBe listOf(FarmShiftEvent.MARKET_EXPIRED)
        expired.state.rewardMoneyBonusPercent shouldBe 0
        expired.state.incidentProgress shouldBe 0
        expired.state.specialIncident shouldBe null
        val idle = FarmShiftEngine.tick(expired.state.copy(phase = FarmPhase.COOLDOWN), order, 30_000L).state
        val next = FarmShiftEngine.start(idle, order, listOf(bed), "WHEAT", 31_000L).state
        next.sequence shouldBe 3L
        next.specialIncident shouldBe null
        next.rewardMoneyBonusPercent shouldBe 0
        next.contributors.isEmpty() shouldBe true
        FarmSpecialIncidentEngine.expireMarket(next, 40_000L).accepted shouldBe false
    }
})
