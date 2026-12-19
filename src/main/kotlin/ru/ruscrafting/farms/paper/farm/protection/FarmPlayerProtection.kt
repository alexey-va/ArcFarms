package ru.ruscrafting.farms.paper.farm.protection

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.AbstractHorse
import org.bukkit.entity.Animals
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Hanging
import org.bukkit.entity.Hoglin
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityPlaceEvent
import org.bukkit.event.entity.PlayerLeashEntityEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.hanging.HangingPlaceEvent
import org.bukkit.event.player.PlayerArmorStandManipulateEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerUnleashEntityEvent
import org.bukkit.event.vehicle.VehicleDestroyEvent
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.farm.admin.FarmWorldAdminService

/** Terrain can be world-wide, but participation, markers and indexing always use the playable region. */
internal fun FarmRuntime.protectsFarmTerrain(location: Location): Boolean =
    if (settings.protectWorld) region.world == location.world else region.contains(location)

/** Denies vanilla edits in dedicated worlds without routing the scenery through farm gameplay. */
internal class FarmPlayerProtection(
    private val runtimes: () -> Collection<FarmRuntime>,
    private val worldAdmin: FarmWorldAdminService,
) : Listener {
    private fun protected(at: Location, actor: Player? = null): Boolean =
        runtimes().any { it.protectsFarmTerrain(at) } && (actor == null || !worldAdmin.isEditing(actor))

    private fun scenery(at: Location, player: Player): Boolean =
        runtimes().any { it.settings.protectWorld && it.region.world == at.world } &&
            runtimes().none { it.region.contains(at) } && !worldAdmin.isEditing(player)

    // The existing field router owns crop validation, restoration and edit mode inside each field.
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        if (scenery(event.block.location, event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        if (scenery(event.blockPlaced.location, event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onUse(event: PlayerInteractEvent) {
        val block = event.clickedBlock ?: return
        if (!protected(block.location, event.player)) return
        when (event.action) {
            Action.PHYSICAL -> event.isCancelled = true
            Action.RIGHT_CLICK_BLOCK -> {
                // Both hands. ArcFarms reads the original click even when vanilla use is denied.
                // Bows, rods, drinking and eating must still work while aiming at the ground.
                event.setUseInteractedBlock(Event.Result.DENY)
                val item = event.item?.type ?: return
                if (!item.isEdible && item !in PERSONAL_ITEMS) event.setUseItemInHand(Event.Result.DENY)
            }
            else -> Unit
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onUseEntity(event: PlayerInteractEntityEvent) {
        val entity = event.rightClicked
        if (entity is Hoglin && event.player.inventory.getItem(event.hand).type == Material.SHIELD) return
        if ((entity is ArmorStand || entity is Hanging || entity is AbstractHorse || entity is Animals) &&
            protected(entity.location, event.player)
        ) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onStand(event: PlayerArmorStandManipulateEvent) {
        if (protected(event.rightClicked.location, event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPlaceEntity(event: EntityPlaceEvent) {
        if (protected(event.entity.location, event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPlaceHanging(event: HangingPlaceEvent) {
        if (protected(event.entity.location, event.player) || protected(event.block.location, event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBreakHanging(event: HangingBreakEvent) {
        val actor = (event as? HangingBreakByEntityEvent)?.remover as? Player
        if (protected(event.entity.location, actor)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDamageDecoration(event: EntityDamageByEntityEvent) {
        if (event.entity !is ArmorStand && event.entity !is Hanging) return
        if (protected(event.entity.location, event.damager as? Player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDestroyVehicle(event: VehicleDestroyEvent) {
        if (protected(event.vehicle.location, event.attacker as? Player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onLeash(event: PlayerLeashEntityEvent) {
        if (protected(event.entity.location, event.player)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onUnleash(event: PlayerUnleashEntityEvent) {
        if (protected(event.entity.location, event.player)) event.isCancelled = true
    }

    private companion object {
        val PERSONAL_ITEMS = setOf(Material.BOW, Material.CROSSBOW, Material.FISHING_ROD, Material.TRIDENT,
            Material.SPYGLASS, Material.SHIELD, Material.POTION, Material.MILK_BUCKET, Material.GOAT_HORN)
    }
}
