package ru.ruscrafting.farms.paper.farm.presentation

import io.kotest.core.spec.style.FunSpec
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.FarmMusicSettings
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmScoreboardPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.harvest.FarmHarvestController
import ru.ruscrafting.farms.paper.farm.incident.route.FarmFoodDeliveryIncident
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController

class FarmHudMusicSafetyTest : FunSpec({
    fun controller(plugin: Plugin): FarmHudController {
        val config = mockk<ArcFarmsConfig> { every { sounds } returns true }
        return FarmHudController(
            plugin = plugin,
            settings = { config },
            locale = mockk<ArcFarmsLocale>(relaxed = true),
            debug = ArcFarmsDebug({ false }) {},
            access = mockk<WorksiteAccessPort>(relaxed = true),
            audience = mockk<WorksiteAudiencePort>(relaxed = true),
            tasks = mockk<WorksiteTaskPort>(relaxed = true),
            care = mockk(relaxed = true),
            delivery = mockk<FarmDeliveryController>(relaxed = true),
            foodDelivery = mockk<FarmFoodDeliveryIncident>(relaxed = true),
            actionIncidents = mockk(relaxed = true),
            special = mockk<FarmSpecialIncidentController>(relaxed = true),
            harvest = mockk<FarmHarvestController>(relaxed = true),
            clock = { 0L },
            scoreboards = mockk<FarmScoreboardPort>(relaxed = true),
        )

    }

    test("farm radio follows the listener, pauses for a raid and never sends its track as a Minecraft sound") {
        val plugin = mockk<Plugin>()
        val hud = controller(plugin)
        val player = mockk<Player>(relaxed = true)
        val runtime = mockk<FarmRuntime>(relaxed = true)
        every { runtime.settings.music } returns FarmMusicSettings(
            true, "radio:valley_comes_alive", 262, 0.65f, "minecraft:music_disc.pigstep",
        )
        every { runtime.state } returns FarmShiftState()

        hud.syncMusic(player, null, 0)
        verify(exactly = 0) { player.stopSound(SoundCategory.MUSIC) }
        hud.syncMusic(player, runtime, 1)
        hud.syncMusic(player, runtime, 300_000)
        verify(exactly = 1) {
            player.setMetadata("arcfarms-radio-track", match { it.owningPlugin == plugin && it.asString() == "valley_comes_alive" })
        }
        verify(exactly = 0) { player.playSound(any<net.kyori.adventure.sound.Sound>(), any<net.kyori.adventure.sound.Sound.Emitter>()) }
        every { runtime.state } returns FarmShiftState(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.RIVAL_RAID)
        hud.syncMusic(player, runtime, 301_000)
        verify(exactly = 1) { player.removeMetadata("arcfarms-radio-track", plugin) }
        verify(exactly = 1) {
            player.playSound(match<net.kyori.adventure.sound.Sound> { it.name().asString() == "minecraft:music_disc.pigstep" },
                any<net.kyori.adventure.sound.Sound.Emitter>())
        }
        every { runtime.state } returns FarmShiftState()
        hud.syncMusic(player, runtime, 302_000)
        hud.syncMusic(player, null, 303_000)
        verify(exactly = 2) { player.setMetadata("arcfarms-radio-track", any()) }
        verify(exactly = 2) { player.removeMetadata("arcfarms-radio-track", plugin) }
    }

    test("leaving the farm stops the whole music channel even without a cached session") {
        val player = mockk<Player>(relaxed = true)
        val plugin = mockk<Plugin>()
        controller(plugin).stopMusic(player, "left_zone")
        verify(exactly = 1) { player.removeMetadata("arcfarms-radio-track", plugin) }

        verify(exactly = 1) { player.stopSound(SoundCategory.MUSIC) }
    }
})
