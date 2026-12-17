package ru.ruscrafting.farms.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class FarmHarvestBatchTest : FunSpec({
    test("all Spawn orders split evenly into complete batches with no lost or duplicated crops") {
        for (total in listOf(1106, 1280, 1920, 2208)) {
            var credited = 0
            var previous = FarmHarvestBatch.at(0, total)
            previous.cartStacks shouldBe 0
            val sizes = mutableListOf<Int>()
            for (done in 1..total) {
                val current = FarmHarvestBatch.at(done, total)
                check(current.size in 100..150 && current.collected in 0..current.size)
                check(current.cartStacks in previous.cartStacks..4)
                if (current.finished > previous.finished) {
                    sizes += previous.size
                    credited += previous.size
                    check(credited == done && current.finished == previous.finished + 1)
                }
                previous = current
            }
            credited shouldBe total
            sizes.size shouldBe previous.count
            previous.finished shouldBe previous.count
            previous.cartStacks shouldBe 4
            previous.collected shouldBe previous.size
        }
    }

    test("reconstruct at the first full load, resume mid-batch and clamp tiny and excessive inputs") {
        FarmHarvestBatch.at(127, 1280).collected shouldBe 127
        val second = FarmHarvestBatch.at(128, 1280)
        second.number shouldBe 2
        second.finished shouldBe 1
        second.collected shouldBe 0
        second.cartStacks shouldBe 1
        FarmHarvestBatch.at(140, 1280).collected shouldBe 12
        FarmHarvestBatch.at(0, 1).size shouldBe 1
        FarmHarvestBatch.at(-1, 1).finished shouldBe 0
        FarmHarvestBatch.at(2, 1).finished shouldBe 1
        FarmHarvestBatch.at(Int.MAX_VALUE, Int.MAX_VALUE).cartStacks shouldBe 4
    }
})
