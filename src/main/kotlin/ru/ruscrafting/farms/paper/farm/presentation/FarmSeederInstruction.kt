package ru.ruscrafting.farms.paper.farm.presentation

import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.paper.farm.care.FarmSeederRole

/** One presentation mapping for every HUD or transition that explains the active seeder stage. */
internal object FarmSeederInstruction {
    fun path(stage: FarmSeederStage?, role: FarmSeederRole): String = when (role) {
        FarmSeederRole.BOARD -> "care.seeder.entry"
        FarmSeederRole.DRIVE -> when (stage) {
            FarmSeederStage.TILLING -> "care.seeder.tilling-instruction"
            FarmSeederStage.PLANTING -> "care.seeder.planting-instruction"
            null -> MessageKey.FARM_CARE_SEEDER_FOLLOWING.path
        }
        FarmSeederRole.JOIN_HELPER -> MessageKey.FARM_CARE_SEEDER_JOIN_HELPER.path
        FarmSeederRole.HELP -> MessageKey.FARM_CARE_SEEDER_HELPER.path
        FarmSeederRole.FULL -> MessageKey.FARM_CARE_SEEDER_FULL.path
        FarmSeederRole.WAITING -> MessageKey.FARM_CARE_SEEDER_WAITING.path
    }

    fun scoreboardPath(stage: FarmSeederStage?, role: FarmSeederRole): String = when {
        role == FarmSeederRole.BOARD -> "scoreboard.hint.care.seeder"
        role == FarmSeederRole.DRIVE && stage != null -> "scoreboard.hint.care.seeder-${stage.name.lowercase()}"
        else -> path(stage, role)
    }
}
