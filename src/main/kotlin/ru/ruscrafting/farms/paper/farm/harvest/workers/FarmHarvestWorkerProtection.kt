package ru.ruscrafting.farms.paper.farm.harvest.workers

import com.destroystokyo.paper.event.entity.EntityPathfindEvent
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityBreedEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityCombustEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityDropItemEvent
import org.bukkit.event.entity.EntityInteractEvent
import org.bukkit.event.entity.EntityMountEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.EntityPortalEvent
import org.bukkit.event.entity.EntityTargetEvent
import org.bukkit.event.entity.EntityTeleportEvent
import org.bukkit.event.entity.EntityTransformEvent
import org.bukkit.event.entity.PlayerLeashEntityEvent
import org.bukkit.event.entity.VillagerCareerChangeEvent
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.world.EntitiesLoadEvent

/** Keep vanilla villager behaviours separate from both player harvests and customer interactions. */
internal class FarmHarvestWorkerProtection(private val workers: FarmHarvestWorkers) : Listener {
    @EventHandler(priority = EventPriority.LOWEST)
    fun onInteract(event: PlayerInteractEntityEvent) {
        if (workers.owns(event.rightClicked)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onInteractAt(event: PlayerInteractAtEntityEvent) = onInteract(event)

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDamage(event: EntityDamageEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onFire(event: EntityCombustEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onTarget(event: EntityTargetEvent) {
        if (event.target?.let(workers::owns) == true) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPathfind(event: EntityPathfindEvent) {
        if (!workers.allowsPath(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onChangeBlock(event: EntityChangeBlockEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onTrample(event: EntityInteractEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPickup(event: EntityPickupItemEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDrop(event: EntityDropItemEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onDeath(event: EntityDeathEvent) {
        if (!workers.owns(event.entity)) return
        event.drops.clear()
        event.droppedExp = 0
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onTransform(event: EntityTransformEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onProfession(event: VillagerCareerChangeEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBreed(event: EntityBreedEvent) {
        if (workers.owns(event.mother) || workers.owns(event.father)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onLeash(event: PlayerLeashEntityEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onMount(event: EntityMountEvent) {
        if (workers.owns(event.entity) || workers.owns(event.mount)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onTeleport(event: EntityTeleportEvent) {
        if (workers.owns(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPortal(event: EntityPortalEvent) = onTeleport(event)

    // On Paper, entities may arrive after ChunkLoadEvent. Do not query or force-load their chunk.
    @EventHandler
    fun onEntitiesLoad(event: EntitiesLoadEvent) = workers.removeOrphans(event.entities)
}
