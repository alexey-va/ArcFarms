package ru.ruscrafting.farms.paper.mine.expedition

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.joml.Vector3f
import ru.ruscrafting.farms.domain.mine.expedition.*
import kotlin.math.abs
import kotlin.math.PI

class MineArkPresentationTest : FunSpec({
    val placement = MineExpeditionPlacement("world", 0, 60, 0, 73)
    val parts = MineDisplayBlueprints.model(MineArkRotor.MODEL)

    test("a confirmed block drives one bounded turn then parks, reversing on the way home") {
        val spin = MineArkPresentation.Spin()
        spin.angle(5_000) shouldBe 0f
        spin.advance(5_000, reverse = false)
        val step = (PI / 3).toFloat()
        spin.angle(5_000 + MOTION_STEP_MILLIS / 2) shouldBe step / 2
        spin.angle(5_000 + MOTION_STEP_MILLIS) shouldBe step
        spin.angle(16_000) shouldBe step
        spin.advance(16_000, reverse = true)
        spin.angle(16_000) shouldBe step
        spin.angle(16_000 + MOTION_STEP_MILLIS) shouldBe 0f
    }

    test("the cutter clears the deck, side housings and the end portal throughout its sweep") {
        val moving = parts.filter { it.moving }
        moving.isNotEmpty() shouldBe true
        for (frame in 0..64) {
            val phase = (frame * PI / 32).toFloat()
            for (part in moving) {
                val center = MineDisplayBlueprints.center(part, phase)
                val rotation = MineDisplayBlueprints.rotation(part, phase)
                for (dx in listOf(-.5f, .5f)) for (dy in listOf(-.5f, .5f)) for (dz in listOf(-.5f, .5f)) {
                    val corner = rotation.transform(Vector3f(part.size).mul(dx, dy, dz)).add(center)
                    (abs(corner.x) < 1.5f && corner.y in .01f..2.99f && corner.z in 7.61f..8.4f) shouldBe true
                }
            }
        }
    }

    test("jam exposes all three real tuff cells through every partial repair and after reload") {
        val plan = MineExpeditionGenerator.plan(MineExpeditionKind.DRILLING_ARK, 73L)
        val mid = plan.stations.getValue("ark_mid")
        var state = MineExpeditionState(placement, MineExpeditionStage.ARK_JAM, branch = 1)
        for (index in listOf(2, 0, 1)) {
            val targets = MineExpeditionObjectives.targets(plan, state, mid)
            targets.map { it.position }.toSet() shouldBe ((0..2) - state.completed).map { mid.offset(it - 1, 1, 8) }.toSet()
            targets.all { it.interaction == MineExpeditionInteraction.BREAK && it.material == "TUFF" } shouldBe true
            val visible = parts.filter { MineArkRotor.visible(it, state.copy()) }
            visible.none { it.moving } shouldBe true
            visible.none { p ->
                p.center.z + p.size.z / 2 > 7.49f && p.center.y + p.size.y / 2 > .99f &&
                    p.center.y - p.size.y / 2 < 2.01f && abs(p.center.x) - p.size.x / 2 < 1.51f
            } shouldBe true
            MineArkRotor.signal(state) shouldBe Material.RED_CONCRETE
            state = MineExpeditionEngine.completeTarget(state, index, 100L).state
            if (state.stage == MineExpeditionStage.ARK_JAM) {
                MineExpeditionEngine.completeTarget(state, index, 101L).accepted shouldBe false
            }
        }
        state.stage shouldBe MineExpeditionStage.ARK_COOLANT
        parts.filter { it.moving }.all { MineArkRotor.visible(it, state) } shouldBe true
        MineArkRotor.signal(state) shouldBe Material.ORANGE_CONCRETE
        state = MineExpeditionEngine.completeTarget(state, 1, 102L).state
        MineArkRotor.signal(state) shouldBe Material.LIGHT_BLUE_CONCRETE
        state = MineExpeditionEngine.completeTarget(state, 0, 103L).state
        MineArkRotor.signal(state) shouldBe Material.SEA_LANTERN
    }

    test("the tray mirrors deposited samples in any order and shows all of them on return") {
        var state = MineExpeditionState(placement, MineExpeditionStage.ARK_CORES, branch = 2)
        fun samples() = parts.filter { it.material == Material.AMETHYST_BLOCK && MineArkRotor.visible(it, state) }
        samples().size shouldBe 0
        state = MineExpeditionEngine.completeTarget(state, 2, 10L).state
        samples().single().center.x shouldBe .94f
        state = MineExpeditionEngine.completeTarget(state, 0, 11L).state
        samples().size shouldBe 2
        state = MineExpeditionEngine.completeTarget(state, 1, 12L).state
        state.stage shouldBe MineExpeditionStage.ARK_HOME
        samples().size shouldBe 3
        state = MineExpeditionState(placement, MineExpeditionStage.ARK_FUEL)
        samples().size shouldBe 0
    }
})
