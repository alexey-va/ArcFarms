package ru.ruscrafting.farms.paper.integration

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.ActivityStatsIndex
import ru.ruscrafting.farms.domain.PendingFarmReward
import ru.ruscrafting.farms.domain.WorksiteJobBoost
import java.util.UUID

/** Optional, synchronous read of loaded LuckPerms data. Never load a user on the Paper thread. */
internal class ArcEcoJobsBoosts(
    private val stats: ActivityStatsIndex,
    private val clock: () -> Long,
    private val plugins: PluginManager = Bukkit.getPluginManager(),
) {
    private var warned = false

    fun apply(activity: ActivityKind, reward: PendingFarmReward): PendingFarmReward {
        val boost = read(reward.playerId, activity)
            ?: stats.player(reward.playerId).jobBoosts?.get(activity)
            ?: return reward
        return boost.applyTo(reward, clock())
    }

    /** An offline contributor can earn a grant after a restart. Keep the original absolute deadlines. */
    fun remember(playerId: UUID): Boolean {
        val player = stats.player(playerId)
        if (player.contributions.isEmpty()) return false
        val boosts = player.jobBoosts.orEmpty().toMutableMap()
        player.contributions.forEach { (kind, units) ->
            if (units <= 0) return@forEach
            val current = read(playerId, kind) ?: return@forEach
            if (current.moneyPercent > 100 || current.experiencePercent > 100) boosts[kind] = current
            else boosts.remove(kind)
        }
        return stats.rememberJobBoosts(playerId, boosts)
    }

    private fun read(playerId: UUID, kind: ActivityKind): WorksiteJobBoost? {
        // Resolve the current generation so a hotload cannot leave an old class loader bound.
        val provider = plugins.getPlugin("ArcEcoJobs")?.takeIf { it.isEnabled } ?: return null
        val jobId = when (kind) {
            ActivityKind.FARM -> "farmer"
            ActivityKind.MINE -> "miner"
            ActivityKind.LUMBER -> "lumberjack"
        }
        val data = try {
            provider.javaClass.getMethod("jobBoosts", UUID::class.java, String::class.java)
                .invoke(provider, playerId, jobId) as? LongArray ?: return null
        } catch (_: ReflectiveOperationException) {
            warn(provider)
            return null
        }
        if (data.size == 4 && data[0] in 100..1_000L && data[1] in 100..1_000L) {
            val boost = WorksiteJobBoost(data[0].toInt(), data[1].toInt(), data[2], data[3])
            if (boost.valid()) return boost
        }
        warn(provider)
        return null
    }

    private fun warn(plugin: Plugin) {
        if (warned) return
        warned = true
        plugin.logger.warning("ArcFarms could not read ArcEcoJobs.jobBoosts, using saved or ordinary shift rewards")
    }
}
