package ru.ruscrafting.farms.paper.farm.incident.route

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import java.util.UUID

class FarmDeliveryRifleTest : FunSpec({
    test("one accepted trigger spends one round and plays all three Garand shot poses") {
        val rifle = FarmDeliveryRifle()
        rifle.shoot(10, 6) shouldBe true
        rifle.shoot(10, 6) shouldBe false
        rifle.shoot(15, 6) shouldBe false
        rifle.loaded shouldBe 7
        (10L..12L).map { rifle.sample(it)?.model } shouldBe
            (1..3).map { "arc:event_sights/m1_garand_fire_hip_$it" }
        rifle.sample(13)?.model shouldBe FarmDeliveryRifle.HIP
        rifle.sample(14) shouldBe null
        rifle.shoot(16, 6) shouldBe true
        rifle.loaded shouldBe 6
    }

    test("automatic reload shows every packed frame and accepts the first shot exactly at its deadline") {
        val rifle = FarmDeliveryRifle()
        repeat(8) { rifle.shoot(it * 6L, 6) shouldBe true }
        val emptyAt = 42L
        val frames = (0L..45L).map { age -> requireNotNull(rifle.sample(emptyAt + age)) }
        rifle.loaded shouldBe 0
        frames.map { it.model }.filter { "_reload_" in it }.distinct() shouldBe
            (1..38).map { "arc:event_sights/m1_garand_reload_" + it.toString().padStart(2, '0') }
        frames.mapNotNull { it.reloadStep } shouldBe (0..7).toList()
        frames.mapNotNull { it.accent }.size shouldBe 3
        rifle.shoot(emptyAt + 45, 6) shouldBe false
        rifle.sample(emptyAt + 46)?.model shouldBe FarmDeliveryRifle.HIP
        rifle.loaded shouldBe 8
        rifle.shoot(emptyAt + 46, 6) shouldBe true
        rifle.loaded shouldBe 7
    }

    test("skipped visual ticks do not extend reload and dismounting preserves each crew member's own clip") {
        val session = FarmFoodDeliverySession(7, "main")
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val rifle = FarmDeliveryRifle()
        session.rifles[first] = rifle
        session.rifles[second] = FarmDeliveryRifle()
        repeat(8) { rifle.shoot(it * 6L, 6) shouldBe true }
        session.transitionToEscort(first)
        session.rifles[first]?.loaded shouldBe 0
        session.rifles[second]?.loaded shouldBe 8
        rifle.shoot(42 + 46L, 6) shouldBe true
        session.releaseParticipant(first) shouldBe true
        session.rifles.keys shouldBe setOf(second)
    }

    test("muzzle never travels past near contact even at a vertical pitch") {
        for (pitch in listOf(-90f, -23f, 0f, 90f)) for (left in listOf(false, true)) {
            val eye = Location(null, 3.0, 64.0, -5.0, 25f, pitch)
            val delta = FarmDeliveryRifleEffects.muzzle(eye, left, .4).toVector().subtract(eye.toVector())
            delta.dot(eye.direction) shouldBe (.37 plusOrMinus .00001)
            (delta.length() < .4) shouldBe true
        }
    }
})
