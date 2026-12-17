package ru.ruscrafting.farms.paper.farm.incident.frost

import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.block.data.type.Campfire
import org.bukkit.block.data.Ageable
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.util.Transformation
import org.joml.AxisAngle4f
import org.joml.Vector3f
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.FarmFrostSettings
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmFrostEngine
import ru.ruscrafting.farms.domain.FarmFrostPlanner
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmBlockLedger
import ru.ruscrafting.farms.paper.FarmNightShiftController
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.block
import ru.ruscrafting.farms.paper.farm.FarmIncidentBedProvider
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.FarmTransitionSink
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteCarryable
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerItemScope
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerItems
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.toFarmPlotPosition
import java.util.UUID

/** Restart-safe frost incident: indexed crops become protected campfires and players carry one log at a time. */
internal class FarmFrostIncident(
    plugin: Plugin,
    private val settings: () -> ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val ledger: FarmBlockLedger,
    private val beds: FarmIncidentBedProvider,
    private val points: FarmPointProvider,
    private val transitions: FarmTransitionSink,
    private val runtimes: () -> Collection<FarmRuntime>,
    private val clock: () -> Long,
    private val night: FarmNightShiftController,
) {
    private data class CarriedWood(val zoneId: String, val sequence: Long, val displayId: UUID)

    private val entityZoneKey = NamespacedKey(plugin, "farm_frost_zone")
    private val entityRoleKey = NamespacedKey(plugin, "farm_frost_role")
    private val itemZoneKey = NamespacedKey(plugin, "farm_frost_wood_zone")
    private val itemSequenceKey = NamespacedKey(plugin, "farm_frost_wood_sequence")
    private val sceneIds = mutableMapOf<String, MutableSet<UUID>>()
    private val campfireMarkerIds = mutableMapOf<String, MutableMap<FarmPlotPosition, UUID>>()
    private val carriedWood = mutableMapOf<UUID, CarriedWood>()
    private val knownCampfires = mutableMapOf<String, List<FarmPlotPosition>>()
    private val exposure = FarmFrostExposure()

    fun initialize(runtime: FarmRuntime): Boolean {
        if (!active(runtime)) return false
        if (!hasConfiguredPoint(runtime)) {
            debug.event(
                "farm_frost_unavailable",
                "zone" to runtime.settings.id,
                "sequence" to runtime.state.sequence,
                "reason" to "missing_firewood_point",
            )
            return false
        }
        runtime.state.frost?.let { frost ->
            knownCampfires[runtime.settings.id] = frost.campfires.map { it.position }
            return true
        }
        val candidates = beds.discover(runtime).mapNotNull { position ->
            val soil = position.block() ?: return@mapNotNull null
            val crop = soil.getRelative(org.bukkit.block.BlockFace.UP)
            if (crop.type.name !in runtime.settings.crops) return@mapNotNull null
            val age = crop.blockData as? Ageable
            if (age != null && age.age < age.maximumAge) return@mapNotNull null
            position
        }
        val frostSettings = runtime.settings.specialIncidents.frost
        val selected = FarmFrostPlanner.select(
            candidates,
            frostSettings.campfireCount(candidates.size),
            runtime.state.placementSequence,
        )
        if (selected.isEmpty()) {
            debug.event(
                "farm_frost_unavailable",
                "zone" to runtime.settings.id,
                "sequence" to runtime.state.sequence,
                "reason" to "no_loaded_mature_indexed_crops",
                "beds" to candidates.size,
            )
            return false
        }
        val soils = selected.mapNotNull(FarmPlotPosition::block)
        ledger.captureActiveCrops(soils, runtime.settings.id)
        val damages = soils.mapNotNull { soil ->
            val crop = soil.getRelative(org.bukkit.block.BlockFace.UP)
            crop.type.takeIf { it.name in runtime.settings.crops }?.let { FarmCropDamage(soil.toFarmPlotPosition(), it.name) }
        }
        val result = FarmFrostEngine.initialize(
            runtime.state,
            damages.map(FarmCropDamage::position),
            clock(),
            frostSettings.targetTemperature,
        )
        if (!result.accepted) return false
        runtime.state = result.state.copy(
            specialDamagedCrops = (runtime.state.specialDamagedCrops + damages).distinctBy(FarmCropDamage::position),
        )
        knownCampfires[runtime.settings.id] = damages.map(FarmCropDamage::position)
        materializeCampfires(runtime, clock())
        state.persistAsync()
        debug.event(
            "farm_frost_initialized",
            "zone" to runtime.settings.id,
            "sequence" to runtime.state.sequence,
            "campfires" to damages.size,
            "temperature_target" to frostSettings.targetTemperature,
        )
        return true
    }

    fun ensure(runtime: FarmRuntime) {
        if (!active(runtime)) {
            if (knownCampfires.containsKey(runtime.settings.id) || sceneIds.containsKey(runtime.settings.id) ||
                campfireMarkerIds.containsKey(runtime.settings.id) || carriedWood.values.any { it.zoneId == runtime.settings.id }
            ) {
                clear(runtime, "inactive")
            } else clearAtmosphere(runtime)
            exposure.clearZone(runtime.settings.id)
            return
        }
        if (!initialize(runtime)) return
        materializeCampfires(runtime, clock())
        ensureWoodpile(runtime)
        syncAtmosphere(runtime)
    }

    fun update(runtime: FarmRuntime, now: Long) {
        if (!active(runtime) || !initialize(runtime)) {
            exposure.clearZone(runtime.settings.id)
            clearAtmosphere(runtime)
            return
        }
        val frostSettings = runtime.settings.specialIncidents.frost
        val result = FarmFrostEngine.tick(
            runtime.state,
            now,
            frostSettings.heatPerSecondPerFire,
            frostSettings.coolingSecondsPerDegree,
        )
        if (result.accepted) {
            transitions.apply(runtime, result, null)
            state.persistAsync()
        }
        if (!active(runtime)) return
        materializeCampfires(runtime, now)
        val players = audience.players(runtime.region)
        syncAtmosphere(runtime, players)
        players.forEach { player ->
            if (isCarrying(player, runtime.settings.id)) updateCarriedDisplay(player, runtime)
            else removeCarriedDisplay(player.uniqueId, runtime.settings.id)
        }
        if (settings().particles) emitCold(runtime, now, players)
    }

    fun updateVisuals(runtime: FarmRuntime, tick: Int) {
        if (tick % 4 != 0 || !active(runtime) || runtime.state.frost == null) return
        val now = clock()
        audience.players(runtime.region).forEach { player ->
            if (player.isDead || player.gameMode == GameMode.SPECTATOR || access.isAdminEditing(player) ||
                !access.hasAccess(player, runtime.settings.permission)
            ) exposure.clear(player)
            else exposure.update(player, runtime, now)
        }
    }

    fun onMove(player: Player, runtime: FarmRuntime?): Boolean {
        if (runtime == null || !active(runtime) || !access.hasAccess(player, runtime.settings.permission)) return false
        if (isServiceItem(player.inventory.itemInMainHand, runtime.settings.id) || carryingSlot(player, runtime.settings.id) >= 0) {
            updateCarriedDisplay(player, runtime)
            val target = nearestCampfire(runtime, player.location) ?: return false
            val result = FarmFrostEngine.fuel(
                runtime.state,
                target,
                player.uniqueId,
                clock(),
                runtime.settings.specialIncidents.frost.fuelSeconds * 1_000L,
            )
            if (!result.accepted) return false
            removeOne(player, runtime.settings.id)
            removeCarriedDisplay(player.uniqueId, runtime.settings.id)
            transitions.apply(runtime, result, player)
            materializeCampfires(runtime, clock())
            audience.showScreenTitle(player, MessageKey.FARM_FROST_FUELED, scope = "frost_fueled")
            if (settings().sounds) player.playSound(player.location, Sound.ITEM_FIRECHARGE_USE, 0.8f, 1.05f)
            debug.event(
                "farm_frost_fueled",
                "zone" to runtime.settings.id,
                "sequence" to runtime.state.sequence,
                "player" to player.name,
                "x" to target.x,
                "y" to target.y,
                "z" to target.z,
            )
            return true
        }
        val woodpile = woodpileLocation(runtime) ?: return false
        WorksiteCarryable.nearest(
            player.location,
            sequenceOf(Unit to woodpile),
            runtime.settings.specialIncidents.frost.pickupRadius,
        ) ?: return false
        return pickupWood(runtime, player)
    }

    fun interact(event: PlayerInteractEntityEvent, runtimes: Collection<FarmRuntime>): Boolean {
        if (role(event.rightClicked) != ROLE_INTERACTION) return false
        event.isCancelled = true
        val zoneId = event.rightClicked.persistentDataContainer
            .get(entityZoneKey, PersistentDataType.STRING) ?: return true
        val runtime = runtimes.firstOrNull { it.settings.id == zoneId } ?: return true
        if (!active(runtime)) return true
        val player = event.player
        if (!access.hasAccess(player, runtime.settings.permission)) {
            audience.sendChat(player, MessageKey.ZONE_LOCKED)
            return true
        }
        if (player.world !== event.rightClicked.world || !WorksiteCarryable.withinInteractionReach(
                player,
                event.rightClicked,
                runtime.settings.specialIncidents.frost.pickupRadius,
            )
        ) return true
        pickupWood(runtime, player)
        return true
    }

    private fun pickupWood(runtime: FarmRuntime, player: Player): Boolean {
        if (isCarrying(player, runtime.settings.id)) {
            updateCarriedDisplay(player, runtime)
            return true
        }
        if (!access.allowInteraction(
                "farm-frost-pickup:${runtime.settings.id}:${player.uniqueId}",
                runtime.settings.inputCooldowns.frostPickupMillis,
            )) return false
        val item = firewoodItem(runtime, player)
        if (player.inventory.addItem(item).isNotEmpty()) {
            audience.sendActionBar(player, MessageKey.FARM_FROST_INVENTORY_FULL)
            return true
        }
        updateCarriedDisplay(player, runtime)
        audience.showScreenTitle(player, MessageKey.FARM_FROST_PICKED_UP, scope = "frost_pickup")
        if (settings().sounds) player.playSound(player.location, Sound.BLOCK_WOOD_HIT, 0.8f, 1.1f)
        return true
    }

    fun owns(entity: Entity): Boolean = entity.persistentDataContainer.has(entityZoneKey, PersistentDataType.STRING)

    fun hasConfiguredPoint(runtime: FarmRuntime): Boolean =
        points.configured(runtime, FarmPointKind.FIREWOOD) != null

    fun protects(location: Location): Boolean {
        val position = location.toFarmPlotPosition().copy(y = location.blockY - 1)
        return knownCampfires.values.any { position in it }
    }

    fun isServiceItem(item: ItemStack?): Boolean = item?.itemMeta?.persistentDataContainer
        ?.has(itemZoneKey, PersistentDataType.STRING) == true

    fun isServiceItem(item: ItemStack?, zoneId: String): Boolean = item?.itemMeta?.persistentDataContainer
        ?.get(itemZoneKey, PersistentDataType.STRING) == zoneId

    fun isCarrying(player: Player, zoneId: String): Boolean = carryingSlot(player, zoneId) >= 0

    fun removeServiceItems(player: Player, zoneId: String? = null, reason: String) {
        val removal = WorksitePlayerItems.removeAll(
            player,
            WorksitePlayerItemScope(armor = true, cursor = false),
        ) { item -> isServiceItem(item) && (zoneId == null || isServiceItem(item, zoneId)) }
        removeCarriedDisplay(player.uniqueId, zoneId)
        if (removal.amount > 0) debug.event(
            "farm_frost_firewood_removed",
            "player" to player.name,
            "zone" to zoneId,
            "count" to removal.amount,
            "reason" to reason,
        )
    }

    fun clearPlayer(player: Player, reason: String) {
        removeServiceItems(player, reason = reason)
        exposure.clear(player)
        runtimes().forEach { runtime -> night.clearAmbientPlayer(frostOwner(runtime.settings.id), player) }
    }

    fun refresh(runtime: FarmRuntime, reason: String) {
        clearScene(runtime.settings.id, reason)
        clearCampfireMarkers(runtime.settings.id)
        if (active(runtime)) {
            ensureWoodpile(runtime)
            ensureCampfireMarkers(runtime)
        }
    }

    fun clear(runtime: FarmRuntime, reason: String, retireDamage: Boolean = true) {
        val positions = (
            knownCampfires.remove(runtime.settings.id).orEmpty() +
                runtime.state.frost?.campfires.orEmpty().map { it.position }
        ).distinct()
        positions.forEach { position ->
            val soil = position.block() ?: return@forEach
            val above = soil.getRelative(org.bukkit.block.BlockFace.UP)
            if (above.type == Material.CAMPFIRE) above.setType(Material.AIR, false)
            ledger.restoreActiveCrop(soil)
        }
        if (retireDamage && positions.isNotEmpty()) {
            val owned = positions.toHashSet()
            runtime.state = runtime.state.copy(
                specialDamagedCrops = runtime.state.specialDamagedCrops.filterNot { it.position in owned },
            )
        }
        clearScene(runtime.settings.id, reason)
        clearCampfireMarkers(runtime.settings.id)
        audience.players(runtime.region).forEach { player ->
            removeServiceItems(player, runtime.settings.id, reason)
        }
        exposure.clearZone(runtime.settings.id)
        clearAtmosphere(runtime)
        debug.event("farm_frost_cleared", "zone" to runtime.settings.id, "reason" to reason, "campfires" to positions.size)
    }

    fun cleanup(reason: String) {
        runtimes().forEach { runtime -> clear(runtime, reason, retireDamage = false) }
        exposure.cleanup()
        sceneIds.clear()
        campfireMarkerIds.clear()
        carriedWood.values.forEach { carried -> Bukkit.getEntity(carried.displayId)?.remove() }
        carriedWood.clear()
        knownCampfires.clear()
    }

    private fun materializeCampfires(runtime: FarmRuntime, now: Long) {
        val frost = runtime.state.frost ?: return
        knownCampfires[runtime.settings.id] = frost.campfires.map { it.position }
        frost.campfires.forEach { fire ->
            val soil = fire.position.block() ?: return@forEach
            val block = soil.getRelative(org.bukkit.block.BlockFace.UP)
            val shouldBeLit = fire.fuelUntil > now
            val current = block.blockData as? Campfire
            if (
                block.type == Material.CAMPFIRE && current != null && current.isLit == shouldBeLit &&
                !current.isSignalFire && !current.isWaterlogged
            ) return@forEach
            val data = (Material.CAMPFIRE.createBlockData() as Campfire).also {
                it.isLit = shouldBeLit
                it.isSignalFire = false
                it.isWaterlogged = false
            }
            block.setBlockData(data, false)
        }
        ensureCampfireMarkers(runtime, now)
    }

    private fun ensureCampfireMarkers(runtime: FarmRuntime, now: Long = clock()) {
        val frost = runtime.state.frost ?: return
        val visuals = runtime.settings.specialIncidents.frost
        val expected = frost.campfires.associateBy { it.position }
        val tracked = campfireMarkerIds.getOrPut(runtime.settings.id, ::linkedMapOf)
        tracked.keys.filter { it !in expected }.toList().forEach { position ->
            tracked.remove(position)?.let(Bukkit::getEntity)?.remove()
        }
        expected.forEach { (position, fire) ->
            val soil = position.block() ?: return@forEach
            val at = soil.location.clone().add(0.5, 1.0 + visuals.campfireMarkerYOffset, 0.5)
            if (!at.world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return@forEach
            val display = (tracked[position]?.let(Bukkit::getEntity) as? ItemDisplay)?.takeIf(Entity::isValid)
                ?: at.world.spawn(at, ItemDisplay::class.java) { entity ->
                    tag(entity, runtime.settings.id, ROLE_CAMPFIRE_MARKER)
                    entity.isPersistent = false
                    entity.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED
                }.also { tracked[position] = it.uniqueId }
            display.teleport(at)
            display.setItemStack(campfireMarkerItem(visuals))
            display.viewRange = visuals.campfireMarkerViewRange
            display.isGlowing = true
            display.glowColorOverride = if (fire.fuelUntil > now) WARM_MARKER_COLOR else FROST_MARKER_COLOR
            display.uniformScale(visuals.campfireMarkerScale)
        }
        if (tracked.isEmpty()) campfireMarkerIds.remove(runtime.settings.id)
    }

    private fun ensureWoodpile(runtime: FarmRuntime) {
        val existing = sceneIds[runtime.settings.id].orEmpty().mapNotNull(Bukkit::getEntity).filter(Entity::isValid)
        if (existing.any { role(it) == ROLE_DISPLAY } && existing.any { role(it) == ROLE_INTERACTION }) return
        existing.forEach(Entity::remove)
        sceneIds.remove(runtime.settings.id)
        val location = woodpileLocation(runtime) ?: return
        if (!location.world.isChunkLoaded(location.blockX shr 4, location.blockZ shr 4)) return
        val frostSettings = runtime.settings.specialIncidents.frost
        val ids = mutableSetOf<UUID>()
        location.world.spawn(location, ItemDisplay::class.java) { display ->
            tag(display, runtime.settings.id, ROLE_DISPLAY)
            display.isPersistent = false
            display.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.valueOf(frostSettings.woodpileDisplayTransform)
            display.setItemStack(woodpileItem(frostSettings))
            display.viewRange = frostSettings.woodpileViewRange
            display.isGlowing = true
            val scale = frostSettings.woodpileScale
            display.transformation = Transformation(
                Vector3f(),
                AxisAngle4f(),
                Vector3f(scale, scale, scale),
                AxisAngle4f(),
            )
            ids += display.uniqueId
        }
        location.world.spawn(location.clone().add(0.0, 0.45, 0.0), Interaction::class.java) { interaction ->
            tag(interaction, runtime.settings.id, ROLE_INTERACTION)
            interaction.isPersistent = false
            interaction.interactionWidth = 1.8f
            interaction.interactionHeight = 1.0f
            interaction.isResponsive = true
            ids += interaction.uniqueId
        }
        sceneIds[runtime.settings.id] = ids
    }

    private fun woodpileLocation(runtime: FarmRuntime): Location? {
        val point = points.configured(runtime, FarmPointKind.FIREWOOD) ?: return null
        val world = Bukkit.getWorld(point.world) ?: return null
        val visuals = runtime.settings.specialIncidents.frost
        return Location(
            world,
            point.x,
            point.y + visuals.woodpileYOffset,
            point.z,
            point.yaw + visuals.woodpileYawOffset,
            0f,
        )
    }

    private fun nearestCampfire(runtime: FarmRuntime, location: Location): FarmPlotPosition? {
        val radius = runtime.settings.specialIncidents.frost.deliveryRadius
        return runtime.state.frost?.campfires.orEmpty().asSequence()
            .mapNotNull { fire ->
                val soil = fire.position.block() ?: return@mapNotNull null
                val center = soil.location.add(0.5, 1.0, 0.5)
                if (center.world !== location.world) null else fire.position to center.distanceSquared(location)
            }
            .filter { it.second <= radius * radius }
            .minByOrNull { it.second }
            ?.first
    }

    private fun firewoodItem(runtime: FarmRuntime, player: Player): ItemStack {
        val item = ItemStack(MaterialRules.material(runtime.settings.specialIncidents.frost.fuelMaterial))
        item.editMeta { meta ->
            meta.displayName(locale.render(MessageKey.FARM_FROST_FIREWOOD_ITEM, player).decoration(TextDecoration.ITALIC, false))
            meta.persistentDataContainer.set(itemZoneKey, PersistentDataType.STRING, runtime.settings.id)
            meta.persistentDataContainer.set(itemSequenceKey, PersistentDataType.LONG, runtime.state.sequence)
        }
        return item
    }

    private fun woodpileItem(frost: FarmFrostSettings): ItemStack = ItemStack(MaterialRules.material(frost.woodpileMaterial)).also { item ->
        if (frost.woodpileCustomModelData > 0) item.editMeta { it.setCustomModelData(frost.woodpileCustomModelData) }
    }

    private fun campfireMarkerItem(frost: FarmFrostSettings): ItemStack =
        ItemStack(MaterialRules.material(frost.campfireMarkerMaterial)).also { item ->
            if (frost.campfireMarkerCustomModelData > 0) {
                item.editMeta { it.setCustomModelData(frost.campfireMarkerCustomModelData) }
            }
        }

    private fun updateCarriedDisplay(player: Player, runtime: FarmRuntime) {
        val visuals = runtime.settings.specialIncidents.frost
        val current = carriedWood[player.uniqueId]
        var display = current?.takeIf { it.zoneId == runtime.settings.id && it.sequence == runtime.state.sequence }
            ?.displayId?.let(Bukkit::getEntity) as? ItemDisplay
        if (display != null && display.world !== player.world) {
            display.remove()
            display = null
        }
        if (display?.isValid != true) {
            current?.displayId?.let(Bukkit::getEntity)?.remove()
            display = player.world.spawn(carriedLocation(player, visuals), ItemDisplay::class.java) { entity ->
                tag(entity, runtime.settings.id, ROLE_CARRIED_WOOD)
                entity.isPersistent = false
                entity.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED
                entity.teleportDuration = 1
            }
            carriedWood[player.uniqueId] = CarriedWood(runtime.settings.id, runtime.state.sequence, display.uniqueId)
        }
        display.setItemStack(ItemStack(MaterialRules.material(visuals.fuelMaterial)))
        display.viewRange = visuals.carriedViewRange
        display.isGlowing = true
        display.uniformScale(visuals.carriedScale)
        if (display.world === player.world) display.teleport(carriedLocation(player, visuals))
    }

    private fun carriedLocation(player: Player, frost: FarmFrostSettings): Location = WorksiteCarryable.carriedLocation(
        player,
        frost.carriedForwardOffset,
        frost.carriedYOffset,
    )

    private fun removeCarriedDisplay(playerId: UUID, zoneId: String? = null) {
        val carried = carriedWood[playerId] ?: return
        if (zoneId != null && carried.zoneId != zoneId) return
        carriedWood.remove(playerId)
        Bukkit.getEntity(carried.displayId)?.remove()
    }

    private fun carryingSlot(player: Player, zoneId: String): Int {
        val sequence = runtimes().firstOrNull { it.settings.id == zoneId }?.state?.sequence ?: return -1
        return WorksitePlayerItems.findInventorySlot(player) { item ->
            isServiceItem(item, zoneId) && item?.itemMeta?.persistentDataContainer
                ?.get(itemSequenceKey, PersistentDataType.LONG) == sequence
        } ?: -1
    }

    private fun removeOne(player: Player, zoneId: String) {
        val slot = carryingSlot(player, zoneId)
        if (slot >= 0) player.inventory.setItem(slot, null)
    }

    private fun emitCold(runtime: FarmRuntime, now: Long, players: List<Player>) {
        if (!access.allowInteraction("farm-frost-particles:${runtime.settings.id}", 1_000)) return
        val frost = runtime.settings.specialIncidents.frost
        runtime.state.frost?.campfires.orEmpty().forEach { fire ->
            val soil = fire.position.block() ?: return@forEach
            val center = soil.location.clone().add(0.5, 1.35, 0.5)
            val viewers = players.filter { it.world === soil.world && it.location.distanceSquared(center) <= 48.0 * 48.0 }
            if (fire.fuelUntil > now) {
                viewers.forEach { it.spawnParticle(Particle.SMALL_FLAME, center, 3, 0.18, 0.15, 0.18, 0.02) }
                return@forEach
            }
            viewers.forEach { it.spawnParticle(Particle.SNOWFLAKE, center, 3, 0.35, 0.2, 0.35, 0.01) }
            var height = 0.45
            while (height <= frost.campfireMarkerParticleHeight) {
                val point = center.clone().add(0.0, height, 0.0)
                viewers.forEach { it.spawnParticle(Particle.DUST, point, 1, 0.08, 0.08, 0.08, 0.0, MARKER_DUST) }
                height += frost.campfireMarkerParticleSpacing
            }
        }
        players.forEach { player ->
            if (player.freezeTicks > 0) {
                player.spawnParticle(Particle.SNOWFLAKE, player.location.add(0.0, 1.2, 0.0), 5, 2.4, 1.0, 2.4, 0.01)
            }
        }
    }

    private fun syncAtmosphere(runtime: FarmRuntime, players: Collection<Player> = audience.players(runtime.region)) {
        val frost = runtime.settings.specialIncidents.frost
        val owner = frostOwner(runtime.settings.id)
        night.syncAmbientTime(owner, players, frost.playerTime, frost.timeTransitionSeconds)
        night.syncAmbientWeather(owner, players, frost.downfall)
    }

    private fun clearAtmosphere(runtime: FarmRuntime) {
        val owner = frostOwner(runtime.settings.id)
        night.clearAmbientTime(owner)
        night.clearAmbientWeather(owner)
    }

    private fun frostOwner(zoneId: String): String = "frost:$zoneId"

    private fun ItemDisplay.uniformScale(scale: Float) {
        transformation = Transformation(Vector3f(), AxisAngle4f(), Vector3f(scale, scale, scale), AxisAngle4f())
    }

    private fun tag(entity: Entity, zoneId: String, role: String) {
        entity.persistentDataContainer.set(entityZoneKey, PersistentDataType.STRING, zoneId)
        entity.persistentDataContainer.set(entityRoleKey, PersistentDataType.STRING, role)
    }

    private fun role(entity: Entity): String? = entity.persistentDataContainer.get(entityRoleKey, PersistentDataType.STRING)

    private fun clearScene(zoneId: String, reason: String) {
        val removed = sceneIds.remove(zoneId).orEmpty().mapNotNull(Bukkit::getEntity).count { entity ->
            entity.remove()
            true
        }
        if (removed > 0) debug.event("farm_frost_scene_cleared", "zone" to zoneId, "reason" to reason, "entities" to removed)
    }

    private fun clearCampfireMarkers(zoneId: String) {
        campfireMarkerIds.remove(zoneId).orEmpty().values.forEach { id -> Bukkit.getEntity(id)?.remove() }
        carriedWood.filterValues { it.zoneId == zoneId }.keys.toList().forEach { playerId ->
            removeCarriedDisplay(playerId, zoneId)
        }
    }

    private fun active(runtime: FarmRuntime): Boolean = runtime.state.phase == FarmPhase.INCIDENT &&
        runtime.state.incidentType == FarmIncidentType.FROST

    private companion object {
        const val ROLE_DISPLAY = "WOODPILE_DISPLAY"
        const val ROLE_INTERACTION = "WOODPILE_INTERACTION"
        const val ROLE_CAMPFIRE_MARKER = "CAMPFIRE_MARKER"
        const val ROLE_CARRIED_WOOD = "CARRIED_WOOD"
        val FROST_MARKER_COLOR: Color = Color.fromRGB(0x8b, 0xd3, 0xff)
        val WARM_MARKER_COLOR: Color = Color.fromRGB(0xff, 0xb0, 0x44)
        val MARKER_DUST = Particle.DustOptions(FROST_MARKER_COLOR, 1.0f)
    }
}
