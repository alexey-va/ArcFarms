package ru.ruscrafting.farms.paper.farm.incident.pest

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.worksite.ServiceItemIdentity
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteServiceItems

/** Keep the old objective identity until its last sword has been retired, even after a phase change. */
internal class FarmPestSwords(
    private val items: WorksiteServiceItems,
    private val locale: ArcFarmsLocale,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
) {
    private val issued = mutableMapOf<String, ServiceItemIdentity>()

    fun identity(runtime: FarmRuntime) = ServiceItemIdentity(
        ActivityKind.FARM, runtime.settings.id, runtime.state.sequence, runtime.state.placementSequence,
        ObjectiveTargetRole("farm_incident"), "pest_sword",
    )

    fun ensure(runtime: FarmRuntime, players: List<Player>) {
        val sword = identity(runtime)
        if (issued[sword.zoneId] != sword) {
            clear(sword.zoneId)
            issued[sword.zoneId] = sword
        }
        for (player in players) {
            if (items.has(player, sword)) continue
            if (items.issueTool(player, sword, Material.IRON_SWORD, locale.render(MessageKey.FARM_PEST_SWORD, player)) == null &&
                access.allowInteraction("farm-equipment-full:${player.uniqueId}", 3_000L)
            ) audience.sendChat(player, MessageKey.FARM_ACTION_INVENTORY_FULL)
        }
    }

    fun leave(player: Player, zoneId: String) {
        val sword = issued[zoneId] ?: return
        while (items.consume(player, sword)) Unit
    }

    fun clear(zoneId: String) {
        if (zoneId !in issued) return
        Bukkit.getOnlinePlayers().forEach { leave(it, zoneId) }
        issued.remove(zoneId)
    }

    fun cleanup() = issued.keys.toList().forEach(::clear)
}
