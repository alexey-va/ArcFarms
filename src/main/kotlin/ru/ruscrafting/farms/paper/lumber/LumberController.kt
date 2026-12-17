package ru.ruscrafting.farms.paper.lumber

import net.kyori.adventure.bossbar.BossBar
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeModifier
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDamageEvent
import org.bukkit.event.player.PlayerAnimationEvent
import org.bukkit.event.player.PlayerAnimationType
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.block.Action
import org.bukkit.inventory.EquipmentSlot
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.LumbermillSettings
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.lumber.*
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetRole
import ru.ruscrafting.farms.domain.worksite.ObjectiveTargetStatus
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.lumber.scene.LumberPresentation
import ru.ruscrafting.farms.paper.lumber.scene.LumberSceneGeometry
import ru.ruscrafting.farms.paper.lumber.scene.LumberYard
import ru.ruscrafting.farms.paper.worksite.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import kotlin.math.floor

internal enum class LumberIndexStatus { PENDING, NO_LOADED_TREE, NO_SAFE_TREE, READY }

/** One shared worksite round. Every accepted transition is durable before its presentation or credit. */
internal class LumberController(
    private val rules: LumbermillSettings,
    private val serverId: String,
    private val locale: ArcFarmsLocale,
    private val access: WorksiteAccessPort,
    private val audience: WorksiteAudiencePort,
    private val storage: WorksiteStatePort,
    private val tasks: WorksiteTaskPort,
    private val serviceItems: WorksiteServiceItems,
    private val presentation: LumberPresentation,
    initial: LumberState = LumberState(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val index: LumberTreeIndex = LumberTreeIndex(tasks),
    private val masks: LumberBlockMask = LumberBlockMask(tasks, storage),
    private val network: WorksiteNetworkPort,
    incidentTethers: WorksiteCrankTethers,
) : WorksiteGuidanceSource {
    var state: LumberState = LumberEngine.recover(initial, initial.tree?.cartHome ?: initial.cart ?: rules.cart, clock())
        private set
    private var committed = state
    private var committedPhaseAt = clock()
    private var outputPausedAt: Long? = null
    private var hasCommitted = false
    private var active = false
    private var pending = false
    val transitionPending: Boolean get() = pending
    private var incidentCommit: Pair<Long, CompletableFuture<Boolean>>? = null
    private var planning = false
    private var resumeRoot = initial.tree?.root?.takeIf {
        initial.phase == LumberPhase.CHOPPING && rules.worksite.contains(it.x, it.y, it.z)
    }
    private var retryIndexAt = 0L
    private var lastPersistWarning = Long.MIN_VALUE
    private var visualTick = 0L
    private var lastAcceptedChopAt: Long? = null
    private val participantIds = linkedSetOf<UUID>()
    private val lastActions = mutableMapOf<UUID, Long>()
    private val waitingForToolSlot = mutableSetOf<UUID>()
    private var cartHome = initial.tree?.cartHome ?: initial.cart ?: rules.cart
    private var slowedCarrier: UUID? = null
    private var ownedBlocks = state.tree?.blocks.orEmpty().mapTo(hashSetOf()) { it.position }
    var indexStatus: LumberIndexStatus = LumberIndexStatus.PENDING
        private set
    fun indexReport() = index.report
    private val guidance = WorksiteGuidancePresenter(audience, access, this)
    private val incidents = LumberIncidentController(rules, locale, access, audience, storage, serviceItems, presentation, incidentTethers)

    fun activate() {
        active = serverId == "spawn"
        if (active && state != LumberState()) stage(state)
    }

    fun tick(now: Long) {
        if (!active) return
        synchronizeParticipants()
        waitingForToolSlot.toList().forEach { id ->
            val player = Bukkit.getPlayer(id)
            if (player == null || id !in participantIds) waitingForToolSlot.remove(id) else ensureTool(player)
        }
        updateOutputClock(now)
        if (participantIds.isEmpty() || pending) return
        if (committed.phase.inYard) {
            val world = Bukkit.getWorld(rules.world) ?: return
            if (LumberYard.available(world, rules, committed) == false) {
                storage.log(Level.WARNING, "Lumber yard fixture unavailable: world=${rules.world} round=${committed.roundId} phase=${committed.phase}; using indoor delivery")
                stage(LumberEngine.unavailableYard(committed, now))
            }
            return
        }
        if (planning || now < retryIndexAt) return
        // Loaded-only capture must wait for a participant, including after a cold start.
        if (committed.phase != LumberPhase.IDLE && (committed.phase != LumberPhase.CHOPPING || resumeRoot == null)) return
        if (!index.ready) beginIndex()
        if (index.ready) beginRound(if (committed.phase == LumberPhase.CHOPPING) resumeRoot else null)
    }

    fun tickFast() {
        if (!active) return
        val now = clock()
        synchronizeParticipants()
        updateOutputClock(now)
        incidents.reconcile(committed, participants(), now)
        if (!pending && participantIds.isNotEmpty() && !committed.phase.inYard) {
            val scheduled = incidents.schedule(committed)
            val next = if (scheduled != committed) scheduled else if (committed.incident != null)
                incidents.update(committed, participants(), effectiveNow(now)) else {
                updateCargo(now)
                val branches = committed.tree?.let(LumberSceneGeometry::branchTargets).orEmpty().map(::position)
                incidents.schedule(LumberEngine.tick(committed, effectiveNow(now), rules.fallTicks, branches))
            }
            if (next != committed) stage(next)
        }
    }

    fun updateVisuals() {
        if (!active) return
        val viewers = visualViewers()
        if (viewers.isEmpty()) {
            presentation.hide()
            return
        }
        val now = clock()
        presentation.render(LumberVisualView(committed, ageTicks(now), viewers,
            if (committed.sawRunning) ageTicks(now).coerceAtMost(LumberEngine.SAW_PASS_TICKS) else 0, now, incidents.crankRadians,
            lastAcceptedChopAt?.let { ((now - it).coerceAtLeast(0) / 50).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
                ?: Int.MAX_VALUE, rules.chopHits))
    }

    private fun visualViewers(): Set<UUID> {
        val players = participants()
        if (players.isEmpty()) return emptySet()
        val hidden = LumberSceneGeometry.maskedTreeBlocks(committed).map { it.position }
        val refreshMask = ++visualTick % 20L == 0L
        return buildSet {
            for (player in players) {
                masks.apply(player, hidden, refreshMask)
                if (masks.ready(player, hidden)) add(player.uniqueId)
            }
        }
    }

    fun onChunkChanged() { if (active && indexStatus != LumberIndexStatus.READY) retryIndexAt = 0L }

    fun onBreakLowest(event: BlockBreakEvent): Boolean {
        if (!eligible(event.player)) return false
        if (protectedTimber(event.block)) { event.isCancelled = true; return true }
        val target = presentation.target(event.player) ?: return false
        if (!axeAction(target) || !hasAxe(event.player)) return false
        event.isCancelled = true
        return true
    }

    fun onBreakHigh(event: BlockBreakEvent): Boolean {
        if (!eligible(event.player)) return false
        val protected = protectedTimber(event.block)
        val handled = handle(event.player, axeOnly = true, nativeBlock = event.block)
        if (!handled && !protected) return false
        event.isCancelled = true
        if (!handled) taskHint(event.player)
        return true
    }

    fun onDamage(event: BlockDamageEvent): Boolean {
        if (!eligible(event.player)) return false
        val protected = protectedTimber(event.block)
        val handled = handle(event.player, axeOnly = true, nativeBlock = event.block)
        if (!handled && !protected) return false
        event.isCancelled = true
        if (!handled) taskHint(event.player)
        return true
    }

    fun onInteract(event: PlayerInteractEvent): Boolean {
        if (event.action == Action.PHYSICAL) return false
        val left = event.action == Action.LEFT_CLICK_AIR || event.action == Action.LEFT_CLICK_BLOCK
        val handled = event.hand == EquipmentSlot.HAND && handle(event.player, axeOnly = left, nativeBlock = event.clickedBlock)
        if (!handled && (left || event.item?.type?.name?.endsWith("_AXE") != true ||
                !eligible(event.player) || event.clickedBlock?.let(::protectedTimber) != true)) return false
        event.isCancelled = true
        if (!left) { event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY); event.setUseItemInHand(org.bukkit.event.Event.Result.DENY) }
        return true
    }

    fun onDisplayInteract(player: Player): Boolean = handle(player, axeOnly = false)

    fun onSwing(event: PlayerAnimationEvent): Boolean =
        event.animationType == PlayerAnimationType.ARM_SWING && handle(event.player, axeOnly = true)

    fun onMove(player: Player): Boolean {
        if (!eligible(player)) {
            if (player.uniqueId in participantIds || state.cartCarrier == player.uniqueId || state.boardsCarrier == player.uniqueId ||
                state.incident?.crankOperator == player.uniqueId) releasePlayer(player)
            return false
        }
        admit(player)
        return true
    }

    private fun handle(player: Player, axeOnly: Boolean, nativeBlock: Block? = null): Boolean {
        if (!eligible(player)) return false
        if (!pending) incidents.schedule(committed).takeIf { it != committed }?.let { stage(it); return true }
        if (committed.incident != null) {
            if (axeOnly) return false
            val input = if (incidents.ownsHose(player)) null else presentation.target(player)
            if (pending) return input != null || incidents.ownsHose(player)
            val next = incidents.input(committed, input, player, effectiveNow(clock())) ?: return false
            admit(player)
            if (next != committed) stage(next)
            return true
        }
        val input = if (nativeBlock != null && committed.phase == LumberPhase.CHOPPING &&
            (ownsBlock(nativeBlock) || isForestTimber(nativeBlock))) nativeChop(player, nativeBlock)
            else presentation.target(player)
        if (input == null) return false
        if (axeOnly && !axeAction(input)) return false
        val needsAxe = axeAction(input) && !hasAxe(player)
        admit(player)
        if (needsAxe) {
            if (ensureTool(player)) taskHint(player, MessageKey.LUMBER_NEED_AXE)
            return true
        }
        if (pending) return true
        // Never start a fall from the saved quarter while its full footprint is still loading.
        if (resumeRoot != null && input.action == LumberAction.CHOP_TREE && committed.chopHits + 1 >= rules.chopHits) {
            taskHint(player, MessageKey.LUMBER_WAIT)
            return true
        }
        val now = clock()
        if (now - (lastActions[player.uniqueId] ?: Long.MIN_VALUE / 2) < rules.actionCooldownMillis) return true
        if (!withinActionReach(player, input)) return true
        lastActions[player.uniqueId] = now
        var next = LumberEngine.act(committed, input, player.uniqueId, effectiveNow(now), rules.chopHits)
        if (input.action == LumberAction.LOAD_CART && next != committed)
            next = next.copy(cart = committed.tree?.let(LumberSceneGeometry::groundStock) ?: cartHome)
        if (next != committed) stage(next)
        return true
    }

    private fun withinActionReach(player: Player, input: LumberInput): Boolean {
        if (committed.phase.inYard) {
            val at = LumberYard.target(committed)
            val eye = player.eyeLocation
            return eye.distanceSquared(Location(player.world, at.x, at.y, at.z)) <= rules.interactionRadius * rules.interactionRadius &&
                LumberYard.available(player.world, rules, committed) == true
        }
        return input.action != LumberAction.LOAD_SAWMILL || inReceivingZone(player.location)
    }

    private fun updateCargo(now: Long) {
        committed.cartCarrier?.let { id ->
            val player = Bukkit.getPlayer(id) ?: return@let
            val pose = committed.cart ?: cartHome
            val at = player.location
            if (at.world.name != pose.world || squared(at.x - pose.x, at.z - pose.z) > 256.0 || kotlin.math.abs(at.y - pose.y) > 3) {
                releasePlayer(player)
                return@let
            }
            if (inReceivingZone(at)) {
                stage(LumberEngine.act(committed, LumberInput(LumberAction.LOAD_SAWMILL), id, effectiveNow(now), rules.chopHits))
                return@let
            }
            val nextPose = LumberLogMotion.advance(pose,
                LumberPose(rules.world, at.x, at.y, at.z, at.yaw), LumberSceneGeometry.LOG_FOLLOW_DISTANCE)
            committed = committed.copy(cart = nextPose)
            state = committed
        }
    }

    private fun beginIndex() {
        val world = Bukkit.getWorld(rules.world) ?: return
        if (planning) return
        planning = true
        indexStatus = LumberIndexStatus.PENDING
        index.rebuild(world, rules) { result ->
            planning = false
            indexStatus = if (result.getOrDefault(0) > 0) LumberIndexStatus.READY
                else if (index.report.roots > 0) LumberIndexStatus.NO_SAFE_TREE else LumberIndexStatus.NO_LOADED_TREE
            retryIndexAt = if (indexStatus == LumberIndexStatus.READY) clock() else clock() + 10_000L
            if (indexStatus != LumberIndexStatus.READY && access.allowInteraction("lumber-index-empty", 60_000L))
                storage.log(Level.WARNING, "Lumber forest has no usable tree: world=${rules.world} status=$indexStatus report=${index.report}; retry=10s")
            result.exceptionOrNull()?.let { storage.log(Level.WARNING, "Lumber forest index failed: world=${rules.world}; retry=10s", it) }
        }
    }

    private fun beginRound(resume: WorksitePosition?) {
        val world = Bukkit.getWorld(rules.world) ?: return
        planning = true
        index.select(world, committed.roundId + 1, resume) { result ->
            planning = false
            if (resume != null && (state.phase != LumberPhase.CHOPPING || state.tree?.root != resume)) return@select
            val tree = result.getOrNull()
            if (tree == null) {
                indexStatus = if (index.report.roots > 0) LumberIndexStatus.NO_SAFE_TREE else LumberIndexStatus.NO_LOADED_TREE
                if (access.allowInteraction("lumber-tree-unavailable", 60_000L)) storage.log(Level.WARNING,
                    "Lumber indexed trees failed current-world validation: world=${rules.world} report=${index.report}; retry=10s")
                index.clear()
                retryIndexAt = clock() + 10_000L
                result.exceptionOrNull()?.let { storage.log(Level.WARNING, "Lumber tree validation failed: world=${rules.world}; retry=10s", it) }
                if (resume == null) participants().forEach { audience.sendActionBar(it, MessageKey.LUMBER_NO_TREE) }
                return@select
            }
            // The first leash pickup starts at the actual fallen stem.
            cartHome = LumberSceneGeometry.groundStock(tree)
            resumeRoot = null
            if (resume == null) stage(LumberEngine.start(committed, tree, cartHome, clock()))
            else if (tree != state.tree) stage(state.copy(tree = tree, cart = cartHome, progressVersion = state.progressVersion + 1))
        }
    }

    private fun stage(next: LumberState) {
        if (next == state && pending) return
        if (next.tree !== state.tree) ownedBlocks = next.tree?.blocks.orEmpty().mapTo(hashSetOf()) { it.position }
        state = next
        if (pending) return
        pending = true
        persistStaged()
    }

    private fun persistStaged() {
        val expected = state
        val token = tasks.lifecycleToken()
        storage.persistAsync().whenComplete { _, failure -> tasks.runSync(token) {
            if (!active) return@runSync
            if (failure != null) {
                if (clock() - lastPersistWarning > 10_000 || lastPersistWarning == Long.MIN_VALUE) {
                    lastPersistWarning = clock()
                    storage.log(Level.WARNING, "Lumber progress awaits durable state: round=${state.roundId} phase=${state.phase}; retry=1s", failure)
                }
                tasks.runLater(token, 20L, ::persistStaged)
            } else if (state != expected) persistStaged()
            else {
                val completed = state.completedRounds > committed.completedRounds
                if (!hasCommitted || committed.phase != state.phase || committed.sawRunning != state.sawRunning || committed.sawPasses != state.sawPasses ||
                    committed.incident != null && state.incident == null && state.phase == LumberPhase.COLLECTING_BOARDS) {
                    committedPhaseAt = clock()
                    outputPausedAt = null
                }
                if (committed.roundId != state.roundId) lastAcceptedChopAt = null
                else if (committed.phase == LumberPhase.CHOPPING && state.chopHits > committed.chopHits)
                    lastAcceptedChopAt = clock()
                committed = state
                hasCommitted = true
                pending = false
                if (completed) {
                    retryIndexAt = maxOf(retryIndexAt, clock() + 4_000L)
                    if (committed.contributors.values.any { it > 0 })
                        network.complete(ActivityKind.LUMBER, null, participantIds.toSet())
                }
                updateOutputClock(clock())
                incidents.reconcile(committed, participants(), clock())
                refreshHaulingSpeed()
                participants().forEach { player ->
                    ensureTool(player)
                    if (completed) audience.showScreenTitle(player, MessageKey.LUMBER_COMPLETE)
                }
                incidentCommit?.let { (generation, result) -> result.complete(committed.incident?.generation == generation) }
                incidentCommit = null
            }
        } }
    }

    private fun synchronizeParticipants() {
        participantIds.toList().forEach { id ->
            val player = Bukkit.getPlayer(id)
            if (player == null) participantIds.remove(id) else if (!eligible(player)) releasePlayer(player)
        }
        Bukkit.getWorld(rules.world)?.players?.filter(::eligible)?.forEach(::admit)
    }

    private fun admit(player: Player) {
        if (!eligible(player)) return
        if (participantIds.add(player.uniqueId)) {
            updateOutputClock(clock())
            setHaulingSpeed(player, committed.cartCarrier == player.uniqueId)
            ensureTool(player)
        }
    }

    private fun ensureTool(player: Player): Boolean {
        if (!eligible(player)) return false
        val expected = currentTool()
        serviceItems.identities(player).filter { it.activity == ActivityKind.LUMBER && it != expected }
            .forEach { while (serviceItems.consume(player, it)) Unit }
        val equipped = when {
            expected == null -> true
            expected.itemId == "lumber_hose" -> incidents.ensureHose(committed, player)
            else -> serviceItems.has(player, expected) ||
                serviceItems.issueTool(player, expected, Material.IRON_AXE, locale.render(MessageKey.LUMBER_AXE_NAME, player)) != null
        }
        if (equipped) waitingForToolSlot.remove(player.uniqueId)
        else if (waitingForToolSlot.add(player.uniqueId)) audience.sendChat(player, MessageKey.FARM_ACTION_INVENTORY_FULL)
        return equipped
    }

    fun releasePlayer(player: Player) {
        waitingForToolSlot.remove(player.uniqueId)
        val owned = participantIds.remove(player.uniqueId)
        updateOutputClock(clock())
        if (!owned && state.cartCarrier != player.uniqueId && state.boardsCarrier != player.uniqueId &&
            state.incident?.crankOperator != player.uniqueId) return
        incidents.releasePlayer(player.uniqueId)
        setHaulingSpeed(player, false)
        if (slowedCarrier == player.uniqueId) slowedCarrier = null
        val next = LumberEngine.release(state, player.uniqueId, cartHome)
        if (next != state) stage(next)
        serviceItems.identities(player).filter { it.activity == ActivityKind.LUMBER }
            .forEach { while (serviceItems.consume(player, it)) Unit }
        lastActions.remove(player.uniqueId)
        masks.release(player)
        if (owned) {
            presentation.release(player)
            guidance.releasePlayer(player)
            audience.removeSidebar(player, "lumber")
        }
    }

    fun releaseIdentity(playerId: UUID) {
        incidents.releasePlayer(playerId)
        Bukkit.getPlayer(playerId)?.let { setHaulingSpeed(it, false) }
        if (slowedCarrier == playerId) slowedCarrier = null
        val next = LumberEngine.release(state, playerId, cartHome)
        if (next != state) stage(next)
    }

    fun isActive(identity: ServiceItemIdentity): Boolean = active && identity == currentTool()
    private fun currentTool(): ServiceItemIdentity? = when (committed.phase) {
        LumberPhase.CHOPPING, LumberPhase.FALLING, LumberPhase.DELIMBING -> axeIdentity()
        else -> incidents.hoseIdentity(committed)
    }
    private fun axeIdentity() = ServiceItemIdentity(ActivityKind.LUMBER, LumberEngine.ZONE_ID,
        committed.roundId, committed.roundId, ObjectiveTargetRole("axe"), "lumber_axe")
    private fun hasAxe(player: Player) = serviceItems.identity(player.inventory.itemInMainHand) == axeIdentity()
    private fun axeAction(input: LumberInput) = input.action in setOf(LumberAction.CHOP_TREE, LumberAction.CUT_BRANCH)
    private fun hasAccess(player: Player) = player.hasPermission(LumbermillSettings.PERMISSION)
    private fun protectedTimber(block: Block) = ownsBlock(block) || isForestTimber(block) || LumberYard.protectsTimber(block)
    private fun ownsBlock(block: Block) = block.world.name == rules.world &&
        WorksitePosition(block.world.name, block.x, block.y, block.z) in ownedBlocks
    private fun isForestTimber(block: Block): Boolean = block.world.name == rules.world &&
        rules.forest.contains(block.x, block.y, block.z) &&
        (block.type.name.endsWith("_LOG") || block.type.name.endsWith("_LEAVES"))
    private fun nativeChop(player: Player, block: Block): LumberInput? {
        val point = WorksitePosition(block.world.name, block.x, block.y, block.z)
        if (committed.tree?.logs?.any { it.position == point } != true) return null
        val eye = player.eyeLocation
        if (eye.world != block.world || squared(eye.x - block.x - .5, eye.z - block.z - .5) +
            (eye.y - block.y - .5).let { it * it } > rules.interactionRadius * rules.interactionRadius) return null
        return LumberInput(LumberAction.CHOP_TREE)
    }

    private fun hintKey(playerId: UUID): MessageKey = incidents.hint(committed, playerId) ?: when {
        committed.phase == LumberPhase.SAWING && committed.sawRunning -> MessageKey.LUMBER_SAWING_RUNNING_HINT
        committed.phase == LumberPhase.HAULING && committed.cartCarrier == playerId -> MessageKey.LUMBER_HAULING_HELD_HINT
        committed.phase == LumberPhase.HAULING && committed.cartCarrier != null -> MessageKey.LUMBER_CART_BUSY
        else -> HINT_KEYS.getValue(committed.phase)
    }

    private fun taskHint(player: Player, key: MessageKey = hintKey(player.uniqueId)) {
        if (access.allowInteraction("lumber-task-hint:${player.uniqueId}", 1_500L)) audience.sendActionBar(player, key)
    }
    private fun eligible(player: Player): Boolean = active && player.world.name == rules.world && player.isOnline && !player.isDead &&
        player.gameMode != GameMode.SPECTATOR && !access.isAdminEditing(player) && hasAccess(player) &&
        player.location.let { rules.worksite.contains(it.blockX, it.blockY, it.blockZ) }

    override fun participants(): Collection<Player> = if (participantIds.isEmpty()) emptyList()
        else participantIds.mapNotNull { Bukkit.getPlayer(it)?.takeIf(::eligible) }

    override fun view(playerId: UUID): WorksiteGuidanceView? {
        val player = Bukkit.getPlayer(playerId)?.takeIf { it.uniqueId in participantIds && eligible(it) } ?: return null
        val (done, total) = incidents.progress(committed) ?: when (committed.phase) {
            LumberPhase.CHOPPING -> committed.chopHits to rules.chopHits
            LumberPhase.DELIMBING -> (committed.branches?.completed ?: 0) to 3
            LumberPhase.SAWING -> committed.sawPasses to 2
            LumberPhase.MARKING_STACK -> 0 to 2
            LumberPhase.SIGNALING_CRANE -> 1 to 2
            else -> 0 to 1
        }
        val event = incidents.definition(committed)
        val phase = event?.let { locale.renderPath(it.titlePath, player) } ?: locale.render(PHASE_KEYS.getValue(committed.phase), player)
        val title = phase
        val progress = locale.render(MessageKey.LUMBER_PROGRESS, player,
            mapOf("done" to locale.text(done), "total" to locale.text(total)))
        val crossing = committed.phase.inYard && (player.location.x < 217 || player.location.z >= 203)
        val hint = if (crossing) MessageKey.LUMBER_CROSS_BRIDGE_HINT else hintKey(playerId)
        val target = when (committed.phase) {
            LumberPhase.CHOPPING -> committed.tree?.let { tree ->
                val root = tree.root
                LumberPose(root.world, root.x + tree.trunkWidth * .5, root.y + 1.0, root.z + tree.trunkWidth * .5)
            }
            LumberPhase.DELIMBING -> committed.tree?.let(LumberSceneGeometry::branchTargets)?.getOrNull(
                committed.branches?.targets?.indexOfFirst { it.status != ObjectiveTargetStatus.COMPLETED } ?: 0)
            LumberPhase.LOADING_CART -> committed.tree?.let(LumberSceneGeometry::felledStock)
            LumberPhase.HAULING -> if (committed.cartCarrier == playerId) LumberSceneGeometry.receivingCenter() else committed.cart
            LumberPhase.MARKING_STACK, LumberPhase.SIGNALING_CRANE -> LumberYard.guide(committed, player.location.x, player.location.z)
            else -> null
        }
        val nextTargets = if (event != null) incidents.targets(committed) else listOfNotNull(target)
        val targets = nextTargets.mapIndexedNotNull { index, pose -> Bukkit.getWorld(pose.world)?.let { world ->
            WorksiteGuidanceTarget("next-$index", ObjectiveTargetRole("next"),
                Location(world, pose.x, pose.y, pose.z), Color.fromRGB(255, 200, 87), bright = true)
        } }
        val key = "lumber:${LumberEngine.ZONE_ID}" + (committed.incident?.let { ":incident:${it.generation}" } ?: "") +
            if (crossing) ":bridge" else ""
        return WorksiteGuidanceView(key, committed.progressVersion,
            title, locale.render(hint, player),
            phase.append(net.kyori.adventure.text.Component.space()).append(progress), done.toFloat() / total,
            BossBar.Color.YELLOW, targets, listOf(phase, progress,
                locale.render(MessageKey.LUMBER_COMPLETED, player, mapOf("count" to locale.text(committed.completedRounds)))),
            quietProgress = true, screenTitles = committed.phase != LumberPhase.IDLE)
    }

    fun updateGuidance(expected: MutableSet<ActivityBarKey>) = guidance.updateHud(clock(), expected)
    fun emitGuidance() = guidance.emitParticles()

    fun cleanup(reason: String) {
        incidentCommit?.second?.complete(false)
        incidentCommit = null
        participantIds.mapNotNull(Bukkit::getPlayer).forEach(::releasePlayer)
        active = false
        pending = false
        planning = false
        index.clear()
        masks.cleanup()
        presentation.cleanup(reason)
        incidents.cleanup()
        slowedCarrier?.let(Bukkit::getPlayer)?.let { setHaulingSpeed(it, false) }
        slowedCarrier = null
        outputPausedAt = null
        participantIds.clear()
        waitingForToolSlot.clear()
        lastActions.clear()
        lastAcceptedChopAt = null
        committed = state
    }

    fun forceIncident(type: LumberIncidentType): Boolean = forceIncidentAsync(type).let { !it.isDone || it.getNow(false) }

    fun forceIncidentAsync(type: LumberIncidentType): CompletableFuture<Boolean> {
        if (!active || pending) return CompletableFuture.completedFuture(false)
        val next = incidents.force(committed, type)
        if (next == committed) return CompletableFuture.completedFuture(false)
        val result = CompletableFuture<Boolean>()
        incidentCommit = next.incidentGeneration to result
        stage(next)
        return result
    }

    private fun updateOutputClock(now: Long) {
        if (committed.phase !in setOf(LumberPhase.COLLECTING_BOARDS, LumberPhase.CRANE_TRANSFER)) { outputPausedAt = null; return }
        if (participantIds.isEmpty()) {
            if (outputPausedAt == null) outputPausedAt = now
        } else outputPausedAt?.let { committedPhaseAt += (now - it).coerceAtLeast(0); outputPausedAt = null }
    }

    private fun effectiveNow(now: Long) = committed.phaseStartedAt + ((outputPausedAt ?: now) - committedPhaseAt).coerceAtLeast(0)
    private fun ageTicks(now: Long) = (((outputPausedAt ?: now) - committedPhaseAt).coerceAtLeast(0) / 50).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    private fun position(pose: LumberPose) = WorksitePosition(pose.world, floor(pose.x).toInt(), floor(pose.y).toInt(), floor(pose.z).toInt())
    private fun inReceivingZone(at: Location): Boolean {
        val center = LumberSceneGeometry.receivingCenter()
        return at.world.name == rules.world && kotlin.math.abs(at.y - center.y) <= 2.0 &&
            kotlin.math.abs(at.x - center.x) <= LumberSceneGeometry.RECEIVING_RADIUS &&
            kotlin.math.abs(at.z - center.z) <= LumberSceneGeometry.RECEIVING_RADIUS
    }

    private fun refreshHaulingSpeed() {
        val next = committed.cartCarrier?.takeIf { id -> Bukkit.getPlayer(id)?.let(::eligible) == true }
        if (next == slowedCarrier) return
        slowedCarrier?.let(Bukkit::getPlayer)?.let { setHaulingSpeed(it, false) }
        slowedCarrier = next
        next?.let(Bukkit::getPlayer)?.let { setHaulingSpeed(it, true) }
    }

    private fun setHaulingSpeed(player: Player, hauling: Boolean) {
        val speed = player.getAttribute(Attribute.MOVEMENT_SPEED) ?: return
        val existing = speed.modifiers.firstOrNull { it.key == HAULING_SPEED_KEY }
        if (!hauling) {
            if (existing != null) speed.removeModifier(existing)
        } else if (existing == null) {
            speed.addTransientModifier(AttributeModifier(HAULING_SPEED_KEY, -.45, AttributeModifier.Operation.MULTIPLY_SCALAR_1))
        }
    }
    private fun squared(x: Double, z: Double) = x * x + z * z

    private companion object {
        val HAULING_SPEED_KEY = NamespacedKey("arcfarms", "lumber_hauling")
        val PHASE_KEYS = LumberPhase.entries.associateWith { MessageKey.valueOf("LUMBER_${it.name}") }
        val HINT_KEYS = LumberPhase.entries.associateWith { MessageKey.valueOf("LUMBER_${it.name}_HINT") }
    }
}
