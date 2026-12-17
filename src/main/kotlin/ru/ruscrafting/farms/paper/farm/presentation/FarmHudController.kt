package ru.ruscrafting.farms.paper.farm.presentation

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound as AdventureSound
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import org.bukkit.Bukkit
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.metadata.FixedMetadataValue
import org.bukkit.plugin.Plugin
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmMusicLoop
import ru.ruscrafting.farms.domain.FarmOrder
import ru.ruscrafting.farms.domain.FarmHarvestBatch
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmSeederStage
import ru.ruscrafting.farms.domain.FarmProcessingStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.seederStage
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.ArcFarmsDebug
import ru.ruscrafting.farms.paper.FarmRuntime
import ru.ruscrafting.farms.paper.FarmScoreboardController
import ru.ruscrafting.farms.paper.FarmScoreboardPort
import ru.ruscrafting.farms.paper.FarmScoreboardRenderer
import ru.ruscrafting.farms.paper.FarmScoreboardView
import ru.ruscrafting.farms.paper.MaterialRules
import ru.ruscrafting.farms.paper.worksite.WorksiteAccessPort
import ru.ruscrafting.farms.paper.worksite.WorksiteAudiencePort
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.paper.worksite.WorksiteTaskPort
import ru.ruscrafting.farms.paper.worksite.WorksiteCooldownTimer
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.care.FarmSeederRole
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.harvest.FarmHarvestController
import ru.ruscrafting.farms.paper.farm.incident.route.FarmFoodDeliveryIncident
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.farm.incident.special.SPECIAL_FARM_INCIDENT_TYPES
import ru.ruscrafting.farms.paper.farm.incident.action.ACTION_FARM_INCIDENT_TYPES
import ru.ruscrafting.farms.paper.farm.incident.action.FarmActionIncidentController
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val RADIO_TRACK = "valley_comes_alive"
private const val RADIO_SOUND = "radio:$RADIO_TRACK"
private const val RADIO_METADATA = "arcfarms-radio-track"

/** Sole owner of farm boss bars, scoreboard sessions, music and task hints. */
internal class FarmHudController(
    private val plugin: Plugin,
    private val settings: () -> ArcFarmsConfig,
    private val locale: ArcFarmsLocale,
    private val debug: ArcFarmsDebug,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val tasks: WorksiteTaskPort,
    private val care: FarmCareController,
    private val delivery: FarmDeliveryController,
    private val foodDelivery: FarmFoodDeliveryIncident,
    private val actionIncidents: FarmActionIncidentController,
    private val special: FarmSpecialIncidentController,
    private val harvest: FarmHarvestController,
    private val clock: () -> Long,
    private val scoreboards: FarmScoreboardPort = FarmScoreboardController(
        FarmScoreboardRenderer(locale),
        { settings().farmScoreboard },
        audience,
    ),
) {
    private val music = FarmMusicLoop()
    private val activityTitles = FarmActivityTitles(locale, audience, debug, special, care)

    fun update(runtimes: Collection<FarmRuntime>): MutableSet<ActivityBarKey> {
        val now = clock()
        val expectedBars = mutableSetOf<ActivityBarKey>()
        val expectedScoreboards = mutableSetOf<UUID>()
        runtimes.forEach { runtime ->
            if (runtime.state.phase !in VISIBLE_PHASES) return@forEach
            if (runtime.state.phase == FarmPhase.COOLDOWN) {
                players(runtime).filterNot(access::isAdminEditing).forEach { player ->
                    audience.updateBar(
                        player,
                        "farm:${runtime.settings.id}",
                        locale.render(
                            MessageKey.FARM_COOLDOWN_BOSSBAR,
                            player,
                            mapOf("seconds" to locale.text(WorksiteCooldownTimer.remainingSeconds(runtime.state.cooldownEndsAt, now))),
                        ),
                        WorksiteCooldownTimer.progress(runtime.state.cooldownEndsAt, now, runtime.rules.cooldownMillis),
                        BossBar.Color.YELLOW,
                        expectedBars,
                    )
                }
                return@forEach
            }
            val order = currentOrder(runtime) ?: return@forEach
            val done = runtime.state.completed(order)
            val onFarm = audience.players(runtime.region)
            if (runtime.state.phase == FarmPhase.CARE || runtime.state.activeIncident() != null) {
                // Also covers connecting or teleporting directly into an ongoing event.
                onFarm.filterNot(access::isAdminEditing).forEach { activityTitles.enter(it, runtime, now) }
            }
            players(runtime, onFarm).filterNot(access::isAdminEditing).forEach { player ->
                val carrying = delivery.isCarrying(runtime.settings.id, player.uniqueId)
                val seederRole = seederRole(runtime, player)
                if (seederRole != null) activityTitles.reconcileSeederHint(player, seederRole)
                val phaseDone = phaseDone(runtime, done)
                val phaseTotal = phaseTotal(runtime, order)
                val key = bossBarKey(runtime, carrying)
                val component = locale.render(
                    key,
                    player,
                    mapOf(
                        "order" to locale.renderPath("order.farm.${order.id}", player),
                        "crop" to MaterialRules.cropComponent(
                            MaterialRules.material(requireNotNull(activeCrop(runtime, order))),
                        ),
                        "requirements" to requirements(runtime, order),
                        "instruction" to instruction(runtime, player, seederRole),
                        "nests" to locale.text(runtime.state.pestNests.size),
                        "pests" to locale.text(runtime.state.pestAlive),
                        "event" to (runtime.state.incidentType?.takeIf { it in NAMED_INCIDENT_TYPES }
                            ?.let { incidentName(runtime, it, player) } ?: Component.empty()),
                        "time" to (runtime.state.specialIncident?.takeIf {
                            runtime.state.incidentType == FarmIncidentType.MARKET && it.marketAccepted
                        }?.let { locale.text(special.marketTime(runtime, it)) }
                            ?: runtime.state.hellGreenhouse?.let { greenhouse ->
                                locale.text(
                                    greenhouse.evacuationSeconds
                                        ?: greenhouse.carried[player.uniqueId]?.let { it.expiresAt - greenhouse.elapsedSeconds }
                                        ?: 0,
                                )
                            }
                            ?: Component.empty()),
                        "done" to locale.text(phaseDone),
                        "total" to locale.text(phaseTotal),
                        "heat" to locale.text(runtime.state.hellGreenhouse?.heat ?: 0),
                        "remaining" to locale.text(
                            if (runtime.state.incidentType == FarmIncidentType.TORNADO) {
                                (runtime.state.incidentRequired - runtime.state.incidentProgress).coerceAtLeast(0)
                            } else phaseTotal - phaseDone,
                        ),
                    ),
                )
                audience.updateBar(
                    player,
                    "farm:${runtime.settings.id}",
                    component,
                    phaseDone.toFloat() / phaseTotal,
                    bossBarColor(runtime.state.phase),
                    expectedBars,
                )
                updateScoreboard(runtime, order, player, phaseDone, phaseTotal, carrying, seederRole, expectedScoreboards)
            }
        }
        activityTitles.expireAbsent(now, settings().taskTitleCooldownMillis)
        scoreboards.reconcile(expectedScoreboards)
        return expectedBars
    }

    fun activityAnnounced(player: Player, runtime: FarmRuntime) = activityTitles.announced(player, runtime, clock())

    fun showCareTitle(player: Player, runtime: FarmRuntime, plantingStarted: Boolean = false) =
        activityTitles.showCare(player, runtime, clock(), plantingStarted)

    fun incidentName(runtime: FarmRuntime, type: FarmIncidentType, player: Player): Component {
        val crop = runtime.state.specialIncident?.crop
        return if (type == FarmIncidentType.GIANT_CROP && crop != null) {
            locale.render(MessageKey.FARM_GIANT_CROP_STARTED, player, mapOf("crop" to locale.renderPath("crop.${crop.lowercase()}", player)))
        } else special.name(type, player)
    }

    fun enter(player: Player, runtime: FarmRuntime) {
        if (access.isAdminEditing(player)) return
        if (runtime.state.phase == FarmPhase.CARE || runtime.state.activeIncident() != null) {
            activityTitles.enter(player, runtime, clock())
            return
        }
        val actionKey = when (runtime.state.phase) {
            FarmPhase.PREPARATION -> MessageKey.FARM_ENTRY_PREPARATION
            FarmPhase.PLANTING -> MessageKey.FARM_ENTRY_PLANTING
            FarmPhase.HARVESTING -> MessageKey.FARM_ENTRY_HARVESTING
            FarmPhase.DELIVERY -> MessageKey.FARM_ENTRY_DELIVERY
            else -> return
        }
        if (audience.isScreenTitleActive(player)) return
        val action = locale.render(
            actionKey,
            player,
            mapOf(
                "crop" to (runtime.state.preparationCrop
                    ?.let(MaterialRules::material)
                    ?.let(MaterialRules::cropComponent)
                    ?: Component.empty()),
            ),
        )
        audience.showScreenTitle(player, MessageKey.FARM_ENTRY_TITLE, mapOf("action" to action), "zone_entry")
    }

    fun taskHint(player: Player, runtime: FarmRuntime, reason: String) {
        if (!access.allowInteraction(
                "farm-task-hint:${runtime.settings.id}:${player.uniqueId}", settings().taskHintCooldownMillis,
            )
        ) return
        when (runtime.state.phase) {
            FarmPhase.PREPARATION -> audience.sendActionBar(player, MessageKey.FARM_PREPARATION_REQUIRED)
            FarmPhase.PLANTING -> audience.sendActionBar(
                player,
                MessageKey.FARM_PLANTING_REQUIRED,
                mapOf("crop" to MaterialRules.cropComponent(MaterialRules.material(requireNotNull(runtime.state.preparationCrop)))),
            )
            FarmPhase.CARE -> audience.sendActionBar(
                player,
                MessageKey.FARM_CARE_REQUIRED,
                mapOf("instruction" to instruction(runtime, player)),
            )
            FarmPhase.INCIDENT -> incidentHint(player, runtime)
            FarmPhase.DELIVERY -> audience.sendActionBar(player, MessageKey.FARM_DELIVERY_REQUIRED)
            FarmPhase.HARVESTING -> currentOrder(runtime)?.let { order ->
                audience.sendActionBar(player, MessageKey.FARM_WRONG_TARGET, mapOf("crops" to harvest.remainingCrops(runtime, order)))
            }
            FarmPhase.COOLDOWN -> audience.sendActionBar(
                player,
                MessageKey.COOLDOWN,
                mapOf("seconds" to locale.text(remainingSeconds(runtime.state.cooldownEndsAt, clock()))),
            )
            FarmPhase.IDLE -> Unit
        }
        debug.event(
            "farm_wrong_action_hint",
            "player" to player.name,
            "zone" to runtime.settings.id,
            "phase" to runtime.state.phase,
            "reason" to reason,
        )
        if (access.allowInteraction(
                "farm-task-title:${runtime.settings.id}:${player.uniqueId}", settings().taskTitleCooldownMillis,
            )
        ) {
            enter(player, runtime)
        }
    }

    fun storyTitle(
        runtime: FarmRuntime,
        beat: String,
        sound: Sound? = null,
        titleAndValues: (Player) -> Pair<Component, Map<String, Component>>,
    ) {
        val orderId = runtime.state.orderId ?: return
        players(runtime).forEach { player ->
            val (title, values) = titleAndValues(player)
            val subtitle = locale.renderPath("story.farm.$orderId.$beat", player, values)
            audience.showScreenTitle(player, title, subtitle)
            debug.message("title", "local", "story.farm.$orderId.$beat", player, title)
            debug.message("subtitle", "local", "story.farm.$orderId.$beat", player, subtitle)
            if (sound != null && settings().sounds) player.playSound(player.location, sound, 0.8f, 1.0f)
        }
    }

    fun syncMusic(player: Player, runtime: FarmRuntime?, now: Long) {
        val configured = runtime?.settings?.music?.takeIf { settings().sounds && it.enabled }
        val transition = if (configured == null) {
            music.remove(player.uniqueId)
        } else {
            val raid = runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.RIVAL_RAID
            val sound = if (raid) configured.rivalRaidSound else configured.sound
            // ARC loops the track for the shared audience. Only native sounds need a client replay.
            val duration = if (sound == RADIO_SOUND) Long.MAX_VALUE else TimeUnit.SECONDS.toMillis(configured.durationSeconds.toLong())
            music.sync(player.uniqueId, sound, now, duration)
        }
        transition.stopSound?.let { sound ->
            if (sound == RADIO_SOUND) player.removeMetadata(RADIO_METADATA, plugin)
            debug.event("farm_music_stopped", "player" to player.name, "sound" to sound)
        }
        transition.playSound?.let { sound ->
            player.stopSound(SoundCategory.MUSIC)
            if (sound == RADIO_SOUND) {
                player.setMetadata(RADIO_METADATA, FixedMetadataValue(plugin, RADIO_TRACK))
            } else {
                player.playSound(musicSound(sound, requireNotNull(configured).volume), AdventureSound.Emitter.self())
            }
            debug.event(
                "farm_music_started",
                "player" to player.name,
                "zone" to requireNotNull(runtime).settings.id,
                "sound" to sound,
            )
        }
        if (transition.stopSound != null && transition.playSound == null) player.stopSound(SoundCategory.MUSIC)
    }

    fun stopMusic(player: Player, reason: String) {
        player.removeMetadata(RADIO_METADATA, plugin)
        music.remove(player.uniqueId).stopSound?.let { sound ->
            debug.event("farm_music_stopped", "player" to player.name, "sound" to sound, "reason" to reason)
        }
        player.stopSound(SoundCategory.MUSIC)
    }

    fun stopAllMusic(reason: String) {
        val stopped = music.clear()
        Bukkit.getOnlinePlayers().forEach { player ->
            player.removeMetadata(RADIO_METADATA, plugin)
            player.stopSound(SoundCategory.MUSIC)
            stopped[player.uniqueId]?.let { sound ->
                debug.event("farm_music_stopped", "player" to player.name, "sound" to sound, "reason" to reason)
            }
        }
    }

    fun removePlayer(player: Player, reason: String, releaseReason: WorksitePlayerReleaseReason? = null) {
        if (releaseReason == WorksitePlayerReleaseReason.QUIT || releaseReason == WorksitePlayerReleaseReason.BACKEND_TRANSFER) {
            activityTitles.disconnect(player)
        }
        scoreboards.remove(player, reason)
        audience.removePlayerBars(player)
        stopMusic(player, reason)
    }

    fun restoreAll(reason: String) = scoreboards.restoreAll(reason)
    fun hideBars() = audience.hideAllBars()
    fun active(playerId: UUID): Boolean = scoreboards.active(playerId)
    fun title(playerId: UUID): String = scoreboards.tabTitle(playerId)
    fun line(playerId: UUID, line: Int): String = scoreboards.tabLine(playerId, line)

    fun reportBatch(runtime: FarmRuntime, batch: FarmHarvestBatch) {
        val values = mapOf("batch" to locale.text(batch.finished), "batches" to locale.text(batch.count))
        players(runtime).filter { access.hasAccess(it, runtime.settings.permission) && !access.isAdminEditing(it) }
            .forEach { player ->
                audience.sendActionBar(player, MessageKey.FARM_BATCH_DONE, values)
                if (settings().particles) {
                    player.spawnParticle(org.bukkit.Particle.COMPOSTER, player.location.add(0.0, 1.0, 0.0), 5, 0.35, 0.3, 0.35, 0.02)
                }
            }
        playMilestone(runtime, Sound.BLOCK_NOTE_BLOCK_HAT, 0.85f + 0.35f * batch.finished / batch.count)
    }

    fun playMilestone(runtime: FarmRuntime, sound: Sound, pitch: Float = 1.0f) {
        if (!settings().sounds) return
        players(runtime).forEach { it.playSound(it.location, sound, 0.85f, pitch) }
    }

    fun playStageFanfare(runtime: FarmRuntime, basePitch: Float) {
        if (!settings().sounds) return
        val recipients = players(runtime).map(Player::getUniqueId)
        recipients.mapNotNull(Bukkit::getPlayer).forEach { player ->
            player.playSound(player.location, Sound.BLOCK_NOTE_BLOCK_CHIME, 0.65f, basePitch)
        }
        tasks.runLater(4L) {
            recipients.mapNotNull(Bukkit::getPlayer).filter { runtime.region.contains(it.location) }.forEach { player ->
                player.playSound(player.location, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.6f, basePitch + 0.18f)
            }
        }
        tasks.runLater(8L) {
            recipients.mapNotNull(Bukkit::getPlayer).filter { runtime.region.contains(it.location) }.forEach { player ->
                player.playSound(player.location, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.55f, basePitch + 0.32f)
            }
        }
    }

    private fun updateScoreboard(
        runtime: FarmRuntime,
        order: FarmOrder,
        player: Player,
        phaseDone: Int,
        phaseTotal: Int,
        carrying: Boolean,
        seederRole: FarmSeederRole?,
        expected: MutableSet<UUID>,
    ) {
        if (!settings().farmScoreboard.enabled) return
        expected += player.uniqueId
        scoreboards.update(
            player,
            runtime.settings.id,
            FarmScoreboardView(
                orderId = order.id,
                phase = runtime.state.phase,
                done = phaseDone,
                total = phaseTotal,
                required = order.required,
                cropProgress = runtime.state.progress,
                careType = runtime.state.careType,
                seederStage = runtime.state.seederStage(),
                seederRole = seederRole,
                incidentType = runtime.state.incidentType,
                processingStage = runtime.state.processing?.stage,
                incidentCrop = runtime.state.processing?.crop ?: runtime.state.specialIncident?.crop,
                marketAccepted = runtime.state.specialIncident?.marketAccepted == true,
                carrying = carrying,
            ),
        )
    }

    private fun phaseDone(runtime: FarmRuntime, orderDone: Int): Int = when (runtime.state.phase) {
        FarmPhase.PREPARATION -> runtime.state.preparationProgress
        FarmPhase.PLANTING -> runtime.state.plantingProgress
        FarmPhase.CARE -> if (runtime.state.careType == FarmCareType.SEEDER) {
            if (runtime.state.seederStage() == FarmSeederStage.TILLING) runtime.state.preparationProgress else runtime.state.plantingProgress
        } else runtime.state.careProgress()
        FarmPhase.INCIDENT -> runtime.state.incidentProgress
        FarmPhase.DELIVERY -> runtime.state.deliveredCrates.size
        else -> orderDone
    }

    private fun phaseTotal(runtime: FarmRuntime, order: FarmOrder): Int = when (runtime.state.phase) {
        FarmPhase.PREPARATION, FarmPhase.PLANTING -> runtime.state.preparationRequired
        FarmPhase.CARE -> if (runtime.state.careType == FarmCareType.SEEDER) runtime.state.preparationRequired else runtime.state.careRequired()
        FarmPhase.INCIDENT -> runtime.state.incidentRequired
        FarmPhase.DELIVERY -> runtime.settings.delivery.crates
        else -> order.totalRequired
    }.coerceAtLeast(1)

    private fun bossBarKey(runtime: FarmRuntime, carrying: Boolean): MessageKey = when (runtime.state.phase) {
        FarmPhase.PREPARATION -> MessageKey.FARM_PREPARATION_BOSSBAR
        FarmPhase.PLANTING -> MessageKey.FARM_PLANTING_BOSSBAR
        FarmPhase.CARE -> MessageKey.FARM_CARE_BOSSBAR
        FarmPhase.INCIDENT -> when (runtime.state.incidentType ?: FarmIncidentType.PESTS) {
            FarmIncidentType.DROUGHT -> MessageKey.FARM_DROUGHT_BOSSBAR
            FarmIncidentType.PESTS -> MessageKey.FARM_INCIDENT_BOSSBAR
            FarmIncidentType.BIRDS -> MessageKey.FARM_BIRDS_BOSSBAR
            FarmIncidentType.FOOD_DELIVERY -> MessageKey.FARM_ROUTE_BOSSBAR
            FarmIncidentType.PROCESSING -> MessageKey.FARM_PROCESSING_BOSSBAR
            FarmIncidentType.BARN_FIRE -> MessageKey.FARM_BARN_FIRE_BOSSBAR
            FarmIncidentType.FROST -> MessageKey.FARM_FROST_BOSSBAR
            FarmIncidentType.BOAR_BREAKOUT -> MessageKey.FARM_BOAR_BREAKOUT_BOSSBAR
            FarmIncidentType.RIVAL_RAID -> MessageKey.FARM_RIVAL_RAID_BOSSBAR
            FarmIncidentType.TORNADO -> MessageKey.FARM_TORNADO_BOSSBAR
            FarmIncidentType.HELL_GREENHOUSE -> MessageKey.FARM_HELL_GREENHOUSE_BOSSBAR
            FarmIncidentType.MARKET -> if (runtime.state.specialIncident?.marketAccepted == true) {
                MessageKey.FARM_MARKET_ACTIVE_BOSSBAR
            } else MessageKey.FARM_MARKET_PENDING_BOSSBAR
            FarmIncidentType.GIANT_CROP,
            FarmIncidentType.CHANNELS,
            FarmIncidentType.NIGHT_SHIFT,
            -> MessageKey.FARM_SPECIAL_BOSSBAR
        }
        FarmPhase.DELIVERY -> if (carrying) MessageKey.FARM_DELIVERY_CARRYING_BOSSBAR else MessageKey.FARM_DELIVERY_BOSSBAR
        else -> MessageKey.FARM_BOSSBAR
    }

    private fun bossBarColor(phase: FarmPhase): BossBar.Color = when (phase) {
        FarmPhase.PREPARATION -> BossBar.Color.WHITE
        FarmPhase.PLANTING -> BossBar.Color.GREEN
        FarmPhase.CARE -> BossBar.Color.BLUE
        FarmPhase.INCIDENT -> BossBar.Color.RED
        FarmPhase.DELIVERY -> BossBar.Color.PURPLE
        else -> BossBar.Color.GREEN
    }

    private fun activeCrop(runtime: FarmRuntime, order: FarmOrder): String? = when {
        runtime.state.phase == FarmPhase.PLANTING -> runtime.state.preparationCrop
        runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.PROCESSING ->
            runtime.state.processing?.crop ?: order.required.keys.firstOrNull()
        runtime.state.phase == FarmPhase.INCIDENT && runtime.state.incidentType == FarmIncidentType.MARKET ->
            runtime.state.specialIncident?.crop ?: order.required.keys.firstOrNull()
        else -> order.required.keys.firstOrNull()
    }

    private fun seederRole(runtime: FarmRuntime, player: Player): FarmSeederRole? =
        runtime.state.seederStage()?.let { care.seederRole(runtime, player) }

    private fun instruction(
        runtime: FarmRuntime,
        player: Player,
        role: FarmSeederRole? = seederRole(runtime, player),
    ): Component {
        runtime.state.tornado?.takeIf { runtime.state.phase == FarmPhase.HARVESTING }?.let { storm ->
            return locale.render(MessageKey.FARM_TORNADO_PROGRESS, player, mapOf(
                "remaining" to locale.text((storm.durationSeconds - storm.elapsedSeconds).coerceAtLeast(0)),
            ))
        }
        if (runtime.state.incidentType == FarmIncidentType.HELL_GREENHOUSE) {
            val greenhouse = runtime.state.hellGreenhouse
            val key = when {
                greenhouse == null -> MessageKey.FARM_HELL_GREENHOUSE_REQUIRED
                else -> MessageKey.FARM_HELL_GREENHOUSE_REQUIRED
            }
            return locale.render(key, player, mapOf(
                "done" to locale.text(greenhouse?.cooled ?: 0),
                "total" to locale.text(runtime.settings.specialIncidents.hellGreenhouse.quota),
                "heat" to locale.text(greenhouse?.heat ?: 0),
                "time" to locale.text(greenhouse?.evacuationSeconds ?: 0),
            ))
        }
        if (runtime.state.incidentType == FarmIncidentType.PROCESSING) {
            val key = when (runtime.state.processing?.stage) {
                FarmProcessingStage.LOADING -> MessageKey.FARM_PROCESSING_LOADING_HINT
                FarmProcessingStage.OPERATING -> MessageKey.FARM_PROCESSING_OPERATING_HINT
                FarmProcessingStage.PACKING -> MessageKey.FARM_PROCESSING_PACKING_HINT
                null -> MessageKey.FARM_PROCESSING_LOADING_HINT
            }
            return locale.render(key, player)
        }
        return runtime.state.careType?.let { type ->
            locale.renderPath(
                if (role != null) FarmSeederInstruction.path(runtime.state.seederStage(), role)
                else "care.${type.name.lowercase()}.instruction",
                player,
                mapOf("total" to locale.text(runtime.state.careRequired())),
            )
        } ?: Component.empty()
    }

    private fun incidentHint(player: Player, runtime: FarmRuntime) {
        val type = runtime.state.incidentType ?: return
        val incident = runtime.state.specialIncident
        if (type == FarmIncidentType.MARKET && incident == null) return
        audience.sendActionBar(
            player,
            farmIncidentHintKey(type, runtime.state.processing?.stage, incident?.marketAccepted == true),
            buildMap {
                if (type in NAMED_INCIDENT_TYPES) put("event", incidentName(runtime, type, player))
                put("done", locale.text(runtime.state.incidentProgress))
                put("total", locale.text(runtime.state.incidentRequired))
                if (type == FarmIncidentType.MARKET && incident != null) {
                    putAll(special.marketValues(runtime, incident, player))
                }
            },
        )
    }

    private fun requirements(runtime: FarmRuntime, order: FarmOrder): Component = Component.join(
        JoinConfiguration.commas(true),
        order.required.entries
            .filter { (crop, required) -> (runtime.state.progress[crop] ?: 0) < required }
            .map { (crop, required) ->
                MaterialRules.cropComponent(MaterialRules.material(crop))
                    .append(Component.space())
                    .append(Component.text("${runtime.state.progress[crop] ?: 0}/$required"))
            },
    )

    private fun currentOrder(runtime: FarmRuntime): FarmOrder? = runtime.state.orderId?.let(runtime.orders::get)
    private fun players(runtime: FarmRuntime, onFarm: List<Player> = audience.players(runtime.region)): List<Player> =
        (onFarm + foodDelivery.participants(runtime) + actionIncidents.participants(runtime) +
            runtime.region.world.players.filter { player -> player.location.let { at ->
                runtime.state.hellGreenhouse?.containsRoom(at.world.name, at.x, at.y, at.z) == true
            } })
            .distinctBy(Player::getUniqueId)
    private fun remainingSeconds(deadline: Long, now: Long): Long = WorksiteCooldownTimer.remainingSeconds(deadline, now)
    private fun musicSound(sound: String, volume: Float): AdventureSound = AdventureSound.sound(
        Key.key(sound),
        AdventureSound.Source.MUSIC,
        volume,
        1.0f,
    )

    private companion object {
        val VISIBLE_PHASES = setOf(
            FarmPhase.PREPARATION,
            FarmPhase.PLANTING,
            FarmPhase.CARE,
            FarmPhase.HARVESTING,
            FarmPhase.INCIDENT,
            FarmPhase.DELIVERY,
            FarmPhase.COOLDOWN,
        )
        val NAMED_INCIDENT_TYPES = SPECIAL_FARM_INCIDENT_TYPES + ACTION_FARM_INCIDENT_TYPES
    }
}

internal fun farmIncidentHintKey(
    type: FarmIncidentType,
    processingStage: FarmProcessingStage?,
    marketAccepted: Boolean,
): MessageKey = when (type) {
    FarmIncidentType.PESTS -> MessageKey.FARM_PESTS_REQUIRED
    FarmIncidentType.DROUGHT -> MessageKey.FARM_DROUGHT_REQUIRED
    FarmIncidentType.BIRDS -> MessageKey.FARM_BIRDS_REQUIRED
    FarmIncidentType.FOOD_DELIVERY -> MessageKey.FARM_ROUTE_REQUIRED
    FarmIncidentType.GIANT_CROP -> MessageKey.FARM_GIANT_CROP_TOOL
    FarmIncidentType.CHANNELS -> MessageKey.FARM_CHANNELS_PROGRESS
    FarmIncidentType.NIGHT_SHIFT -> MessageKey.FARM_SPECIAL_PROGRESS
    FarmIncidentType.MARKET -> if (marketAccepted) MessageKey.FARM_MARKET_ACTIVE else MessageKey.FARM_MARKET_REQUIRED
    FarmIncidentType.PROCESSING -> when (processingStage) {
        FarmProcessingStage.LOADING -> MessageKey.FARM_PROCESSING_LOADING_HINT
        FarmProcessingStage.OPERATING -> MessageKey.FARM_PROCESSING_OPERATING_HINT
        FarmProcessingStage.PACKING -> MessageKey.FARM_PROCESSING_PACKING_HINT
        null -> MessageKey.FARM_PROCESSING_LOADING_HINT
    }
    FarmIncidentType.BARN_FIRE -> MessageKey.FARM_BARN_FIRE_AIM_HINT
    FarmIncidentType.FROST -> MessageKey.FARM_FROST_REQUIRED
    FarmIncidentType.BOAR_BREAKOUT -> MessageKey.FARM_BOAR_BREAKOUT_REQUIRED
    FarmIncidentType.RIVAL_RAID -> MessageKey.FARM_RIVAL_RAID_REQUIRED
    FarmIncidentType.TORNADO -> MessageKey.FARM_TORNADO_REQUIRED
    FarmIncidentType.HELL_GREENHOUSE -> MessageKey.FARM_HELL_GREENHOUSE_REQUIRED
}
