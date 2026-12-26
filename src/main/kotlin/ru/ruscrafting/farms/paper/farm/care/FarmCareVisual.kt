package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Location
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import ru.ruscrafting.farms.config.FarmCareVisualSettings
import ru.ruscrafting.farms.config.FarmItemDisplayTransform
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules

/** Keeps ItemsAdder display identity and Bukkit transform mapping out of the care state controller. */
internal fun FarmCareVisualSettings.matches(display: ItemDisplay): Boolean {
    val stack = display.itemStack
    return stack.type.name == material &&
        (customModelData <= 0 || stack.itemMeta.customModelData == customModelData)
}

internal val FarmItemDisplayTransform.bukkit: ItemDisplay.ItemDisplayTransform
    get() = when (this) {
        FarmItemDisplayTransform.GROUND -> ItemDisplay.ItemDisplayTransform.GROUND
        FarmItemDisplayTransform.FIXED -> ItemDisplay.ItemDisplayTransform.FIXED
        FarmItemDisplayTransform.HEAD -> ItemDisplay.ItemDisplayTransform.HEAD
    }

internal fun FarmCareVisualSettings.matches(role: FarmCareRole, active: List<Entity>): Boolean = when {
    role == FarmCareRole.HIVE && FarmPollinationHive.vanilla(this) -> FarmPollinationHive.matches(active)
    role == FarmCareRole.ANIMAL -> true
    role == FarmCareRole.COVER_ANCHOR -> active.singleOrNull() is Interaction
    else -> active.filterIsInstance<ItemDisplay>().singleOrNull()?.let(::matches) == true
}

internal fun FarmCareVisualSettings.spawn(
    runtime: FarmRuntime,
    target: FarmCareTarget,
    location: Location,
    presentation: FarmCarePresentation,
    mark: (Entity) -> Unit,
): List<Entity> {
    if (target.role == FarmCareRole.HIVE && FarmPollinationHive.vanilla(this)) {
        return FarmPollinationHive.spawn(runtime, location, mark)
    }
    val interactionOffset = if (target.role == FarmCareRole.APPLE) runtime.settings.appleInteractionYOffset else 0.05
    fun interaction() = location.world.spawn(location.clone().add(0.0, interactionOffset, 0.0), Interaction::class.java) { entity ->
        entity.interactionWidth = if (target.role == FarmCareRole.COVER_ANCHOR) 1.45f else 1.15f
        entity.interactionHeight = if (target.role == FarmCareRole.APPLE) 1.15f else 1.45f
        entity.isResponsive = true
        entity.isPersistent = false
        mark(entity)
    }
    if (target.role == FarmCareRole.COVER_ANCHOR) return listOf(interaction())
    val stack = ItemStack(MaterialRules.material(material))
    if (customModelData > 0) {
        val meta = stack.itemMeta
        meta.setCustomModelData(customModelData)
        stack.itemMeta = meta
    }
    val displayOffset = if (target.role == FarmCareRole.APPLE) runtime.settings.appleDisplayYOffset else displayYOffset
    val display = location.world.spawn(location.clone().add(0.0, displayOffset, 0.0), ItemDisplay::class.java) { entity ->
        entity.setItemStack(stack)
        entity.itemDisplayTransform = displayTransform.bukkit
        presentation.scale(
            entity,
            if (target.role == FarmCareRole.APPLE) runtime.settings.appleDisplayScale else displayScale,
        )
        entity.viewRange = ru.ruscrafting.farms.paper.farm.FarmFieldPoiVisibility.fullField(runtime.settings.displayViewRange)
        entity.isGlowing = true
        entity.glowColorOverride = if (target.complete) FarmCarePresentation.SUCCESS_COLOR else presentation.color(target.role)
        entity.isPersistent = false
        mark(entity)
    }
    return listOf(display, interaction())
}
