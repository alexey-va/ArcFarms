package ru.ruscrafting.farms.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeExactly
import io.kotest.matchers.shouldBe

class FarmSeederFormationTest : FunSpec({
    test("restore the interrupted rig without replaying, rewarding or dropping manual work") {
        val patch = List(1413) { FarmPlotPosition("farm", it % 48, 64, it / 48) }
        val players = List(3) { java.util.UUID.randomUUID() }
        val old = FarmShiftState(
            phase = FarmPhase.PREPARATION, sequence = 115, orderId = "bakery_supply",
            preparationCrop = "WHEAT", preparationPatch = patch, preparationRequired = 1272,
            preparationReleased = true, preparationProgress = 1040, tilledPlots = patch.take(1040).toSet(),
            contributors = players.zip(listOf(904, 100, 36)).toMap(),
        )
        val rig = FarmSeederFormation.recover(old, 2, 256)
        rig.phase shouldBe FarmPhase.CARE
        rig.seederStage shouldBe FarmSeederStage.TILLING
        rig.mechanizedPreparation shouldBe true
        rig.preparationPatch shouldBe patch
        rig.tilledPlots shouldBe old.tilledPlots
        rig.contributors shouldBe old.contributors
        rig.preparationProgress shouldBe 1040
        rig.preparationRequired shouldBe 1272
        rig.preparationReleased shouldBe true
        FarmSeederFormation.recover(rig, 2, 256) shouldBe rig
        FarmShiftEngine.workSeeder(rig, old.tilledPlots, players.first()).accepted shouldBe false
        val result = FarmShiftEngine.workSeeder(rig, patch.drop(1040).toSet(), players.first())
        result.contribution shouldBe 232
        result.state.seederStage shouldBe FarmSeederStage.PLANTING
        val planting = old.copy(phase = FarmPhase.PLANTING, tilledPlots = patch.toSet(), preparationProgress = patch.size,
            plantingProgress = 20, plantedPlots = patch.take(20).toSet())
        val resumed = FarmSeederFormation.recover(planting, 2, 256)
        resumed.seederStage shouldBe FarmSeederStage.PLANTING
        resumed.plantedPlots shouldBe planting.plantedPlots
        val manual = old.copy(sequence = 116)
        FarmSeederFormation.recover(manual, 2, 256) shouldBe manual
        FarmSeederFormation.recover(old, 0, 256) shouldBe old
        FarmSeederFormation.recover(old, 2, 1413) shouldBe old
    }

    test("three working sections form a centered row behind the horse") {
        val positions = FarmSeederFormation.implementPositions(
            world = "world",
            horseX = 10.0,
            horseY = 65.0,
            horseZ = 20.0,
            directionX = 0.0,
            directionZ = 2.0,
            sections = 3,
            leadDistance = 2.5,
            spacing = 1.4,
        )

        positions.map(FarmMachinePosition::x) shouldBe listOf(11.4, 10.0, 8.6)
        positions.forEach { position ->
            position.y.shouldBeExactly(65.0)
            position.z.shouldBeExactly(17.5)
        }
    }

    test("formation direction is normalized and zero direction falls back safely") {
        FarmSeederFormation.implementPositions(
            "world", 0.0, 65.0, 0.0, 3.0, 4.0, 1, 5.0, 1.0,
        ).single() shouldBe FarmMachinePosition("world", -3.0, 65.0, -4.0)

        FarmSeederFormation.implementPositions(
            "world", 0.0, 65.0, 0.0, 0.0, 0.0, 1, 2.0, 1.0,
        ).single() shouldBe FarmMachinePosition("world", 0.0, 65.0, -2.0)
    }

    test("formation rejects an unbounded team") {
        shouldThrow<IllegalArgumentException> {
            FarmSeederFormation.implementPositions(
                "world", 0.0, 65.0, 0.0, 0.0, 1.0, 6, 2.0, 1.0,
            )
        }
    }
})
