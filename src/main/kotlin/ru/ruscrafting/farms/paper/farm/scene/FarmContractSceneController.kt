package ru.ruscrafting.farms.paper.farm.scene

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import org.bukkit.Bukkit
import org.bukkit.Chunk
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.farms.domain.FarmHarvestBatch
import ru.ruscrafting.farms.paper.farm.harvest.workers.FarmHarvestWorkers
import org.bukkit.Location
import org.bukkit.Sound
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmContractPlanner
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmContractSceneManager
import ru.ruscrafting.farms.paper.FarmContractSceneRole
import ru.ruscrafting.farms.paper.FarmContractSceneSpec
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksiteStatePort
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.enterprise.FarmEnterprisePort
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.platform.FarmTextDisplayRenderer

/** Complete high-level lifecycle for the customer, cart and delivered cargo scene. */
internal class FarmContractSceneController(
    plugin: Plugin,
    private val settings: () -> ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val state: WorksiteStatePort,
    private val points: FarmPointProvider,
    private val special: FarmSpecialIncidentController,
    textDisplays: FarmTextDisplayRenderer,
    private val runtimes: () -> Collection<FarmRuntime>,
    private val enterprise: FarmEnterprisePort? = null,
    private val workers: FarmHarvestWorkers? = null,
    displays: PaperPacketDisplays? = null,
    private val harvestProgress: FarmHarvestProgress? = null,
) {
    private val scene = FarmContractSceneManager(plugin, debug, textDisplays, displays)

    fun owns(entity: Entity): Boolean = scene.owns(entity) || workers?.owns(entity) == true

    fun onChunkLoad(chunk: Chunk) {
        workers?.onChunkLoad(chunk)
        scene.onChunkLoad(chunk)
    }

    fun beforeChunkUnload(chunk: Chunk) {
        workers?.onChunkUnload(chunk)
    }

    fun updateDepartures(tick: Long) = scene.updateDepartures(tick)

    fun updateAmbient(runtime: FarmRuntime, editing: Boolean) {
        if (editing || runtime.state.phase !in STOCK_PHASES || runtime.state.tornado != null) {
            clearAmbient(runtime.settings.id)
            return
        }
        val players = audience.players(runtime.region).filter {
            it.isOnline && !it.isDead && !access.isAdminEditing(it) && access.hasAccess(it, runtime.settings.permission)
        }
        if (runtime.settings.harvestWorkers) workers?.tick(runtime, players, System.currentTimeMillis())
        else workers?.clear(runtime.settings.id)
        harvestProgress?.update(runtime, players)
    }

    fun ensure(runtime: FarmRuntime, depart: Boolean = false) {
        if (runtime.state.phase != FarmPhase.HARVESTING) workers?.clear(runtime.settings.id)
        if (runtime.state.phase !in STOCK_PHASES) harvestProgress?.clear(runtime.settings.id)
        val order = currentOrder(runtime)
        if (order == null || runtime.state.phase == FarmPhase.IDLE) {
            clear(runtime, "contract_inactive")
            return
        }
        val recoveredMilestone = FarmContractPlanner.harvestMilestone(runtime.state.completed(order), order.totalRequired)
        if (recoveredMilestone > runtime.state.harvestMilestone) {
            runtime.state = runtime.state.copy(harvestMilestone = recoveredMilestone)
            state.persistAsync()
            debug.event(
                "farm_contract_scene_milestone_reconciled",
                "zone" to runtime.settings.id,
                "sequence" to runtime.state.sequence,
                "milestone" to recoveredMilestone,
            )
        }
        val customerPoint = points.resolve(runtime, FarmPointKind.CUSTOMER)
        val cartPoint = points.resolve(runtime, FarmPointKind.CART)
        val visual = runtime.settings.contractCartVisual
        val customerWorld = Bukkit.getWorld(customerPoint.world) ?: return
        val cartWorld = Bukkit.getWorld(cartPoint.world) ?: return
        if (customerWorld !== cartWorld) return
        val customerLocation = Location(customerWorld, customerPoint.x, customerPoint.y, customerPoint.z, customerPoint.yaw, 0f)
        val cartLocation = Location(
            cartWorld,
            cartPoint.x,
            cartPoint.y + visual.yOffset,
            cartPoint.z,
            cartPoint.yaw + visual.yawOffset,
            0f,
        )
        if (!runtime.region.contains(customerLocation) || !runtime.region.contains(cartLocation)) return
        val market = runtime.state.specialIncident?.takeIf {
            runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.MARKET
        }
        val showCustomer = runtime.settings.showContractCustomer
        val project = if (showCustomer) enterprise?.projectView(runtime.settings.id) else null
        val projectLabel = project?.let {
            locale.renderPath(
                "companies.participation.world-project",
                null,
                mapOf(
                    "stage" to locale.text(it.completedMilestones),
                    "orders" to locale.text(it.contributions),
                    "target" to locale.text(it.nextMilestone ?: it.contributions),
                ),
            )
        }
        val spec = FarmContractSceneSpec(
            zoneId = runtime.settings.id,
            sequence = runtime.state.sequence,
            customerType = order.customerType,
            customerLocation = customerLocation,
            cartLocation = cartLocation,
            cartItem = sceneItem(visual.material, visual.customModelData),
            cartDisplayTransform = visual.displayTransform,
            cartScale = visual.scale,
            loadItem = sceneItem(order.cartLoadMaterial, order.cartLoadCustomModelData),
            loadCount = if (depart) 4 else FarmHarvestBatch.at(runtime.state.completed(order), order.totalRequired).cartStacks,
            loadYOffset = visual.loadYOffset,
            loadScale = visual.loadScale,
            viewRange = visual.viewRange,
            customerLabel = if (!showCustomer) Component.empty() else locale.render(
                MessageKey.FARM_CUSTOMER_HOLOGRAM,
                null,
                mapOf(
                    "customer" to locale.renderPath("customer.${order.customerType.name.lowercase()}.name", null),
                    "order" to locale.renderPath("order.farm.${order.id}", null),
                ),
            ).let { label -> projectLabel?.let { label.append(Component.newline()).append(it) } ?: label },
            enterpriseBadgeItem = enterpriseBadge(project),
            customerName = market?.let { locale.renderPath("farm.market-buyer-name", null) },
            customerGlowing = market?.marketAccepted == false,
            hiddenRoles = FarmContractSceneVisibility.hiddenRoles(runtime.state.phase, runtime.state.incidentType, showCustomer),
        )
        if (depart && runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.FOOD_DELIVERY) {
            scene.depart(spec, runtime.region, Bukkit.getCurrentTick().toLong(), settings().particles, settings().sounds)
        } else scene.ensure(spec)
    }

    fun interact(player: Player, entity: Entity) {
        val identity = scene.metadata(entity) ?: return
        val runtime = runtimes().firstOrNull { it.settings.id == identity.zoneId } ?: return
        if (runtime.state.sequence != identity.sequence || !runtime.region.contains(entity.location)) return
        if (!access.hasAccess(player, runtime.settings.permission)) {
            audience.sendChat(player, MessageKey.ZONE_LOCKED)
            return
        }
        val market = runtime.state.specialIncident?.takeIf {
            identity.role in setOf(FarmContractSceneRole.CUSTOMER, FarmContractSceneRole.CUSTOMER_INTERACTION) &&
                runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.MARKET
        }
        // The scene cooldown limits repeated chat/sounds, not reopening an actionable dialog.
        if (market == null && !access.allowInteraction(
                "farm-contract-scene:${identity.zoneId}:${identity.role}:${player.uniqueId}",
                runtime.settings.inputCooldowns.contractSceneMillis,
            )) return
        val order = currentOrder(runtime) ?: return
        debug.event(
            "farm_contract_scene_interaction",
            "zone" to identity.zoneId,
            "sequence" to identity.sequence,
            "order" to order.id,
            "role" to identity.role,
            "player" to player.name,
            "market" to (runtime.state.incidentType == FarmIncidentType.MARKET),
            "market_accepted" to runtime.state.specialIncident?.marketAccepted,
        )
        when (identity.role) {
            FarmContractSceneRole.CUSTOMER,
            FarmContractSceneRole.CUSTOMER_INTERACTION,
            -> if (market != null) special.openMarket(player, runtime, market)
                else interactCustomer(player, entity, runtime, order)
            FarmContractSceneRole.CART,
            FarmContractSceneRole.CART_INTERACTION,
            FarmContractSceneRole.CART_LOAD,
            -> if (runtime.state.phase != FarmPhase.DELIVERY) {
                audience.sendActionBar(player, MessageKey.FARM_CART_LOAD, mapOf(
                    "order" to locale.renderPath("order.farm.${order.id}", player),
                    "done" to locale.text(runtime.state.completed(order)),
                    "total" to locale.text(order.totalRequired),
                ))
            } else audience.sendActionBar(
                player,
                MessageKey.FARM_CART_PROGRESS,
                mapOf(
                    "order" to locale.renderPath("order.farm.${order.id}", player),
                    "done" to locale.text(runtime.state.deliveredCrates.size),
                    "total" to locale.text(runtime.settings.delivery.crates),
                ),
            )
            FarmContractSceneRole.CUSTOMER_LABEL,
            FarmContractSceneRole.ENTERPRISE_BADGE -> Unit
        }
    }

    fun clear(runtime: FarmRuntime, reason: String) {
        clearAmbient(runtime.settings.id)
        scene.clearZone(runtime.settings.id, reason)
    }

    private fun clearAmbient(zone: String) {
        workers?.clear(zone)
        harvestProgress?.clear(zone)
    }

    fun clearAmbient() {
        workers?.cleanup()
        harvestProgress?.cleanup()
    }

    fun cleanup(reason: String) {
        clearAmbient()
        scene.cleanupLoaded(reason)
    }

    private companion object {
        val STOCK_PHASES = setOf(FarmPhase.HARVESTING, FarmPhase.DELIVERY)
    }

    private fun interactCustomer(player: Player, entity: Entity, runtime: FarmRuntime, order: FarmOrder) {
        audience.sendChat(
            player,
            MessageKey.FARM_CUSTOMER_EXPLANATION,
            mapOf(
                "customer" to locale.renderPath("customer.${order.customerType.name.lowercase()}.name", player),
                "order" to locale.renderPath("order.farm.${order.id}", player),
                "reason" to locale.renderPath("customer-request.${order.id}", player),
                "requirements" to cropAmounts(order.required, player),
                "remaining" to cropAmounts(
                    order.required.mapValues { (crop, required) ->
                        (required - (runtime.state.progress[crop] ?: 0)).coerceAtLeast(0)
                    },
                    player,
                ),
            ),
        )
        if (settings().sounds) player.playSound(entity.location, Sound.ENTITY_VILLAGER_YES, 0.65f, 1.05f)
    }

    @Suppress("DEPRECATION")
    private fun sceneItem(material: String, customModelData: Int): ItemStack =
        ItemStack(MaterialRules.material(material)).also { item ->
            if (customModelData <= 0) return@also
            val meta = item.itemMeta
            meta.setCustomModelData(customModelData)
            item.itemMeta = meta
        }

    private fun currentOrder(runtime: FarmRuntime): FarmOrder? = runtime.state.orderId?.let(runtime.orders::get)

    @Suppress("DEPRECATION")
    private fun enterpriseBadge(project: ru.ruscrafting.farms.domain.enterprise.WorksiteEnterpriseProjectProgress?): ItemStack? {
        val material = FarmEnterpriseBadge.material(project?.completedMilestones) ?: return null
        return sceneItem(material, 0)
    }

    private fun cropAmounts(amounts: Map<String, Int>, player: Player): Component = Component.join(
        JoinConfiguration.commas(true),
        amounts.map { (crop, amount) ->
            locale.renderPath("crop.${crop.lowercase()}", player)
                .append(Component.text(" × $amount"))
        },
    )
}

internal object FarmEnterpriseBadge {
    fun material(stage: Int?): String? = when (stage) {
        1 -> "WHEAT"
        2 -> "HAY_BLOCK"
        3 -> "GOLDEN_HOE"
        else -> null
    }
}

internal object FarmContractSceneVisibility {
    private val CART_ROLES = setOf(
        FarmContractSceneRole.CART,
        FarmContractSceneRole.CART_INTERACTION,
        FarmContractSceneRole.CART_LOAD,
    )
    private val MOBILE_CART_INCIDENTS = setOf(FarmIncidentType.FOOD_DELIVERY, FarmIncidentType.RIVAL_RAID)

    fun hiddenRoles(
        phase: FarmPhase,
        incidentType: FarmIncidentType?,
        showCustomer: Boolean = true,
    ): Set<FarmContractSceneRole> = buildSet {
        val incident = incidentType.takeIf { phase == FarmPhase.INCIDENT }
        if (phase == FarmPhase.COOLDOWN || incident in MOBILE_CART_INCIDENTS) addAll(CART_ROLES)
        if (!showCustomer) {
            add(FarmContractSceneRole.CUSTOMER_LABEL)
            if (incident != FarmIncidentType.MARKET) add(FarmContractSceneRole.CUSTOMER)
        }
    }
}
