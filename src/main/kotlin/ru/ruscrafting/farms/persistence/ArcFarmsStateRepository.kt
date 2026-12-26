package ru.ruscrafting.farms.persistence

import ru.arc.persistence.CoalescingAsyncWriter
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.toPersistentList
import ru.ruscrafting.farms.domain.ActivityKind
import ru.ruscrafting.farms.domain.ArcFarmsState
import ru.ruscrafting.farms.domain.DomainIdentifiers
import ru.ruscrafting.farms.domain.FARM_CHANNEL_ROUTE_NAME
import ru.ruscrafting.farms.domain.FarmSpecialIncidentEngine
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmIncidentOrderVersion
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmHellGreenhouseEngine
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmProcessingStage
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmTornadoState
import ru.ruscrafting.farms.domain.PendingFarmReward
import ru.ruscrafting.farms.domain.FarmRewardLedger
import ru.ruscrafting.farms.domain.WorksiteJobBoost
import ru.ruscrafting.farms.domain.FarmRewardMoneyState
import ru.ruscrafting.farms.domain.MinePhase
import ru.ruscrafting.farms.domain.MineResource
import ru.ruscrafting.farms.domain.MineShiftState
import ru.ruscrafting.farms.domain.mine.expedition.MineExpeditionEngine
import ru.ruscrafting.farms.domain.MAX_FARM_PATCH_PLOTS
import ru.ruscrafting.farms.domain.MAX_FARM_INCIDENTS
import ru.ruscrafting.farms.domain.MAX_FARM_SPECIAL_PLOTS
import ru.ruscrafting.farms.domain.PlayerActivityStats
import ru.ruscrafting.farms.domain.ShiftOutcome
import ru.ruscrafting.farms.domain.enterprise.WorksiteEnterpriseLedger
import ru.ruscrafting.farms.domain.enterprise.WorksiteEnterpriseCapitalLedger
import ru.ruscrafting.farms.domain.enterprise.WorksiteEnterpriseFinancingSnapshot
import ru.ruscrafting.farms.domain.enterprise.WorksiteEnterpriseSnapshot
import ru.ruscrafting.farms.domain.enterprise.MAX_ENTERPRISE_MONEY_CENTS
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ArcFarmsPersistenceHealth(
    val pendingRequests: Int,
    val completedRequests: Long,
    val failedRequests: Long,
    val lastDurationMillis: Long,
    val maxDurationMillis: Long,
)

class ArcFarmsStateRepository(dataRoot: Path) : AutoCloseable {
    private val statePath = dataRoot.resolve("data/state.json")
    private val store = AtomicJsonStore(
        path = statePath,
        type = ArcFarmsState::class.java,
        emptyValue = ::ArcFarmsState,
        validate = ::validateState,
        gson = LumberStateJson.gson,
    )
    private val writer = CoalescingAsyncWriter<ArcFarmsState> { state -> store.saveAsync(state) }
    private val pendingRequests = AtomicInteger()
    private val completedRequests = AtomicLong()
    private val failedRequests = AtomicLong()
    private val lastDurationMillis = AtomicLong()
    private val maxDurationMillis = AtomicLong()

    @Volatile private var preparedState: ArcFarmsState? = null

    fun load(): ArcFarmsState = preparedState ?: loadPrepared().let { state ->
        state.copy(stats = state.stats.toPersistentMap(), lumbermills = state.lumbermills.orEmpty().toPersistentMap(), farmPerks = state.farmPerks.orEmpty().toPersistentMap(),
            claimedFarmRewardSequences = state.claimedFarmRewardSequences.toPersistentMap(),
            farmRewardMoneyDeliveries = state.farmRewardMoneyDeliveries.orEmpty().toPersistentMap(),
            pendingFarmRewards = state.pendingFarmRewards.toPersistentList())
    }.also { preparedState = it }

    private fun loadPrepared(): ArcFarmsState {
        val state = store.load()
        val farms = state.farms.mapValues { (_, farm) ->
            val normalized = if (farm.diseaseDamagedCrops == null) {
                farm.copy(diseaseDamagedCrops = emptyList())
            } else farm
            val legacyTornado = normalized.takeIf {
                it.phase == FarmPhase.INCIDENT && it.incidentType == FarmIncidentType.TORNADO
            }?.let {
                it.copy(
                    phase = FarmPhase.HARVESTING, incidentCrop = null, incidentType = null,
                    incidentProgress = 0, incidentRequired = 0, incidentResolved = false,
                    specialIncident = null,
                    incidentsResolved = (it.incidentsResolved + 1).coerceAtMost(MAX_FARM_INCIDENTS),
                    tornado = FarmTornadoState(it.specialIncident?.points.orEmpty(), it.incidentProgress,
                        if (it.specialIncident == null) 45 else it.incidentRequired),
                )
            } ?: normalized
            val resolved = maxOf(legacyTornado.incidentsResolved, if (legacyTornado.incidentResolved) 1 else 0)
            val completedLegacyIncident = legacyTornado.phase == FarmPhase.HARVESTING &&
                legacyTornado.incidentResolved && legacyTornado.incidentType == null && legacyTornado.incidentCrop != null
            if (resolved == legacyTornado.incidentsResolved && !completedLegacyIncident) {
                legacyTornado
            } else {
                legacyTornado.copy(
                    incidentsResolved = resolved,
                    incidentCrop = if (completedLegacyIncident) null else legacyTornado.incidentCrop,
                    incidentProgress = if (completedLegacyIncident) 0 else legacyTornado.incidentProgress,
                    incidentRequired = if (completedLegacyIncident) 0 else legacyTornado.incidentRequired,
                )
            }
        }
        val stats = state.stats.mapValues { (_, playerStats) ->
            if (playerStats.weeklyContributions == null) {
                playerStats.copy(weeklyContributions = emptyMap())
            } else {
                playerStats
            }
        }
        val mines = state.mines.mapValues { (_, mine) ->
            val normalized = MineResource.normalizeProgress(mine.minedByMaterial)
            if (normalized == mine.minedByMaterial) mine else mine.copy(minedByMaterial = normalized)
        }
        val pausedFarmZones = state.pausedFarmZones.orEmpty()
        val farmPerks = state.farmPerks.orEmpty()
        val loadedEnterprise = state.worksiteEnterprise ?: WorksiteEnterpriseSnapshot()
        val worksiteEnterprise = loadedEnterprise.copy(
            financing = loadedEnterprise.financing ?: WorksiteEnterpriseFinancingSnapshot(),
            weeks = loadedEnterprise.weeks.mapValues { (_, week) ->
                if (week.rewardWorkerCreditsCents == null) week.copy(rewardWorkerCreditsCents = emptyMap()) else week
            },
        )
        val rewardMoney = state.farmRewardMoneyDeliveries.orEmpty()
        return if (
            stats == state.stats && farms == state.farms && mines == state.mines && pausedFarmZones == state.pausedFarmZones &&
            farmPerks == state.farmPerks && worksiteEnterprise == state.worksiteEnterprise &&
            rewardMoney == state.farmRewardMoneyDeliveries && state.lumbermills != null
        ) {
            state
        } else {
            state.copy(
                farms = farms,
                mines = mines,
                lumbermills = state.lumbermills.orEmpty(),
                pausedFarmZones = pausedFarmZones,
                stats = stats,
                farmPerks = farmPerks,
                worksiteEnterprise = worksiteEnterprise,
                farmRewardMoneyDeliveries = rewardMoney,
            )
        }
    }

    fun saveAsync(state: ArcFarmsState): CompletableFuture<Unit> {
        val started = System.nanoTime()
        pendingRequests.incrementAndGet()
        return submitDistinct(state).whenComplete { _, failure ->
            pendingRequests.decrementAndGet()
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            lastDurationMillis.set(elapsed)
            maxDurationMillis.accumulateAndGet(elapsed, ::maxOf)
            if (failure == null) completedRequests.incrementAndGet() else failedRequests.incrementAndGet()
        }
    }

    fun health(): ArcFarmsPersistenceHealth = ArcFarmsPersistenceHealth(
        pendingRequests = pendingRequests.get(),
        completedRequests = completedRequests.get(),
        failedRequests = failedRequests.get(),
        lastDurationMillis = lastDurationMillis.get(),
        maxDurationMillis = maxDurationMillis.get(),
    )

    private fun submitDistinct(state: ArcFarmsState): CompletableFuture<Unit> = writer.submit(state)

    fun saveBlocking(state: ArcFarmsState) {
        saveAsync(state).get(SAVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    fun closeAsync(): CompletableFuture<Unit> = writer.closeAsync().thenCompose { store.closeAsync() }

    override fun close() { closeAsync() }

    private companion object {
        const val SAVE_TIMEOUT_SECONDS = 15L
        const val MAX_ZONE_CONTRIBUTORS = 10_000
        val ZONE_ID = Regex("[a-z0-9_-]{1,48}")
        val CONTENT_ID = Regex("[A-Z0-9_]{2,64}")
        val INTRODUCTION_EVENT_ID = Regex("[a-zA-Z0-9_.:-]{1,160}")

        fun validateState(state: ArcFarmsState) {
            require(state.schemaVersion == ArcFarmsState.SCHEMA_VERSION) { "Unsupported ArcFarms state schema" }
            require(state.farms.size <= 256 && state.mines.size <= 256) {
                "ArcFarms state contains too many zones"
            }
            require(state.stats.size <= 1_000_000) { "ArcFarms player statistics are unbounded" }
            require(state.farms.keys.all(ZONE_ID::matches)) { "ArcFarms state contains an invalid farm zone id" }
            require(state.pausedFarmZones.orEmpty().size <= 256 && state.pausedFarmZones.orEmpty().all(ZONE_ID::matches)) {
                "ArcFarms paused farm zones are invalid"
            }
            require(state.mines.keys.all(ZONE_ID::matches)) { "ArcFarms state contains an invalid mine zone id" }
            state.farms.values.forEach(::validateFarm)
            state.mines.values.forEach(::validateMine)
            require(state.lumbermills.orEmpty().size <= 1 && state.lumbermills.orEmpty().keys.all(ZONE_ID::matches)) {
                "ArcFarms lumber state contains invalid zones"
            }
            state.lumbermills.orEmpty().values.forEach(ru.ruscrafting.farms.domain.lumber.LumberStateValidation::validate)
            state.stats.values.forEach(::validateStats)
            WorksiteEnterpriseLedger().replace(state.worksiteEnterprise ?: WorksiteEnterpriseSnapshot())
            WorksiteEnterpriseCapitalLedger().replace(state.worksiteEnterprise?.financing)
            ru.ruscrafting.farms.domain.enterprise.WorksiteEnterpriseParticipationLedger().replace(state.worksiteEnterprise?.participation)
            require(state.farmPerks.orEmpty().size <= 1_000_000) { "Farm perk ledgers are unbounded" }
            state.farmPerks.orEmpty().values.forEach { perks ->
                require(perks.weekStartEpochDay >= 0 && perks.spentPoints >= 0) { "Farm perk ledger is invalid" }
                perks.foodPurchase?.let { food ->
                    require(runCatching { java.util.UUID.fromString(food.id) }.isSuccess) { "Invalid food purchase id" }
                    require(food.material in setOf("BREAD", "COOKED_BEEF", "GOLDEN_CARROT")) { "Invalid food material" }
                    require(food.amount in 1..64 && food.price in 1..1_000_000 && food.chargedWeek >= 0) { "Invalid food purchase" }
                }
                require(perks.activeUntil.size <= ru.ruscrafting.farms.domain.FarmPerkType.entries.size) {
                    "Farm perk ledger contains too many active perks"
                }
                require(perks.activeUntil.values.all { it in 0 until Long.MAX_VALUE }) {
                    "Farm perk expiry is invalid"
                }
            }
            require(state.pendingFarmRewards.size <= 10_000) { "Pending farm rewards are unbounded" }
            require(state.pendingFarmRewards.map(PendingFarmReward::id).distinct().size == state.pendingFarmRewards.size) {
                "Pending farm rewards contain duplicate ids"
            }
            state.pendingFarmRewards.forEach(::validateFarmReward)
            require(state.farmRewardMoneyDeliveries.orEmpty().size <= FarmRewardLedger.MAX_MONEY_DELIVERIES) {
                "Farm money outcome journal is unbounded"
            }
            state.farmRewardMoneyDeliveries.orEmpty().forEach { (id, delivery) ->
                validateFarmReward(delivery.reward)
                require(id == delivery.reward.id && delivery.reward.moneyCents > 0L &&
                    delivery.state in FarmRewardMoneyState.entries) { "Farm money outcome record is invalid" }
                require((state.claimedFarmRewardSequences[delivery.reward.claimKey] ?: -1L) >= delivery.reward.sequence) {
                    "Farm money outcome has no durable reward claim"
                }
            }
            require(state.claimedFarmRewardSequences.size <= 1_000_000) { "Claimed farm reward watermarks are unbounded" }
            require(state.claimedFarmRewardSequences.keys.all(REWARD_CLAIM_KEY::matches)) {
                "Claimed farm reward watermark contains an invalid key"
            }
            require(state.claimedFarmRewardSequences.values.all { it in 0 until Long.MAX_VALUE }) {
                "Claimed farm reward watermark contains an invalid sequence"
            }
        }

        private fun validateFarm(farm: FarmShiftState) {
            validateSequenceAndTimes(farm.sequence, farm.startedAt, farm.cooldownEndsAt)
            require(farm.placementSequence in 0 until Long.MAX_VALUE) { "Farm placement sequence is invalid" }
            farm.orderId?.let { require(ZONE_ID.matches(it)) { "Farm order id is invalid" } }
            require(farm.progress.size <= 12 && farm.progress.keys.all(CONTENT_ID::matches)) {
                "Farm crop progress is invalid"
            }
            require(farm.progress.values.all { it in 0..100_000 }) { "Farm crop progress is outside supported bounds" }
            require(farm.harvestCheckpoint in 0..10) { "Farm harvest checkpoint is invalid" }
            require(farm.harvestMilestone in 0..4) { "Farm harvest milestone is invalid" }
            require(farm.incidentsResolved in 0..MAX_FARM_INCIDENTS) { "Farm incident completion count is invalid" }
            require(farm.incidentOrderVersion in FarmIncidentOrderVersion.entries) { "Farm incident order version is invalid" }
            listOf(farm.preparationCrop, farm.incidentCrop).filterNotNull().forEach {
                require(CONTENT_ID.matches(it)) { "Farm crop id is invalid" }
            }
            validateContributors(farm.contributors)

            require(farm.preparationPatch.size <= MAX_FARM_PATCH_PLOTS) { "Farm preparation patch is invalid" }
            val patch = farm.preparationPatch.toHashSet()
            require(patch.size == farm.preparationPatch.size) { "Farm preparation patch is invalid" }
            farm.preparationPatch.forEach(::validatePlot)
            farm.tilledPlots.forEach(::validatePlot)
            farm.plantedPlots.forEach(::validatePlot)
            require(patch.containsAll(farm.tilledPlots)) { "Farm tilled plots escaped their patch" }
            require(farm.plantedPlots.all(farm.tilledPlots::contains)) { "Farm planted plots were not tilled" }
            require(farm.preparationProgress >= 0 && farm.plantingProgress >= 0 && farm.preparationRequired >= 0) {
                "Farm preparation progress is negative"
            }
            if (farm.preparationPatch.isEmpty()) {
                require(
                    farm.tilledPlots.isEmpty() && farm.plantedPlots.isEmpty() && farm.preparationProgress == 0 &&
                        farm.plantingProgress == 0 && farm.preparationRequired == 0,
                ) { "Empty farm preparation patch contains progress" }
            } else {
                require(farm.preparationCrop != null) { "Farm preparation patch has no crop" }
                require(farm.preparationRequired in 1..farm.preparationPatch.size) {
                    "Farm preparation quota escaped its patch"
                }
                require(farm.preparationProgress == farm.tilledPlots.size) { "Farm tilling progress drifted from its plots" }
                require(farm.plantingProgress == farm.plantedPlots.size) { "Farm planting progress drifted from its plots" }
            }

            require(farm.careTargets.size <= 512 && farm.careTargets.map { it.id }.distinct().size == farm.careTargets.size) {
                "Farm care state is invalid"
            }
            farm.careTargets.forEach { target ->
                require(target.id in 0..511 && target.required in 1..8 && target.progress in 0..target.required) {
                    "Farm care target progress is invalid"
                }
                validatePoint(target.position)
            }
            require(
                farm.careGoal == null ||
                    (farm.careTargets.isNotEmpty() && farm.careGoal in 1..farm.careTargets.sumOf { it.required }),
            ) { "Farm care goal is invalid" }
            if (farm.phase == FarmPhase.CARE) {
                require(
                    farm.careType != null && farm.careTargets.isNotEmpty() &&
                        (farm.careType == FarmCareType.SEEDER || farm.careProgress() < farm.careRequired()),
                ) {
                    "Active farm care state is incomplete"
                }
            }
            require(
                farm.seederStage == null ||
                    (farm.phase == FarmPhase.CARE && farm.careType == FarmCareType.SEEDER),
            ) { "Farm seeder stage escaped machine care" }
            if (farm.phase == FarmPhase.CARE && farm.careType == FarmCareType.SEEDER) {
                require(farm.careTargets.count { it.role == FarmCareRole.SEEDER_HORSE } == 1) {
                    "Farm seeder state must contain one horse"
                }
            }

            require(farm.incidentProgress >= 0 && farm.incidentRequired in 0..1_024) { "Farm incident progress is invalid" }
            require(farm.incidentRequired == 0 || farm.incidentProgress <= farm.incidentRequired) {
                "Farm incident progress exceeds its quota"
            }
            require(farm.droughtPlots.size <= 64 && farm.droughtDamagedPlots.size <= 4_096) {
                "Farm drought state is unbounded"
            }
            farm.droughtPlots.forEach(::validatePlot)
            farm.droughtDamagedPlots.forEach(::validatePlot)
            require(farm.pestNests.size <= 16 && farm.pestNests.distinctBy { it.position }.size == farm.pestNests.size) {
                "Farm pest nests are invalid"
            }
            farm.pestNests.forEach { nest ->
                validatePlot(nest.position)
                require(nest.health in 1..20 && nest.spawned in 0..64) { "Farm pest nest state is invalid" }
            }
            require(farm.pestAlive in 0..32 && farm.pestDamagedCrops.size <= 4_096) { "Farm pest state is unbounded" }
            require(farm.pestDamagedCrops.distinctBy(FarmCropDamage::position).size == farm.pestDamagedCrops.size) {
                "Farm pest crop damage contains duplicate plots"
            }
            farm.pestDamagedCrops.forEach { damage ->
                validatePlot(damage.position)
                require(CONTENT_ID.matches(damage.crop)) { "Farm pest crop damage has an invalid crop" }
            }
            require(farm.diseaseDamagedCrops.orEmpty().size <= 4_096) { "Farm disease crop damage is unbounded" }
            require(
                farm.diseaseDamagedCrops.orEmpty().distinctBy(FarmCropDamage::position).size ==
                    farm.diseaseDamagedCrops.orEmpty().size,
            ) { "Farm disease crop damage contains duplicate plots" }
            farm.diseaseDamagedCrops.orEmpty().forEach { damage ->
                validatePlot(damage.position)
                require(CONTENT_ID.matches(damage.crop)) { "Farm disease crop damage has an invalid crop" }
            }
            farm.hellGreenhouse?.let { greenhouse ->
                require(farm.phase == FarmPhase.INCIDENT && farm.incidentType == FarmIncidentType.HELL_GREENHOUSE) {
                    "Farm hell greenhouse state escaped its active incident"
                }
                FarmHellGreenhouseEngine.validate(greenhouse)
                greenhouse.points.forEach(::validatePoint)
                require(farm.incidentRequired in 1..(if (greenhouse.layoutVersion >= 2) 16 else greenhouse.points.size)) { "Farm hell greenhouse quota is invalid" }
                require(farm.incidentProgress == greenhouse.cooled.coerceAtMost(farm.incidentRequired)) {
                    "Farm hell greenhouse progress drifted from cooled peppers"
                }
            }
            farm.specialIncident?.let { special ->
                require(
                    farm.phase == FarmPhase.INCIDENT && farm.incidentType in setOf(
                        FarmIncidentType.GIANT_CROP,
                        FarmIncidentType.CHANNELS,
                        FarmIncidentType.NIGHT_SHIFT,
                        FarmIncidentType.MARKET,
                        FarmIncidentType.BIRDS,
                        FarmIncidentType.FOOD_DELIVERY,
                        FarmIncidentType.BARN_FIRE,
                        FarmIncidentType.BOAR_BREAKOUT,
                        FarmIncidentType.RIVAL_RAID,
                        FarmIncidentType.TORNADO,
                    ),
                ) { "Farm special incident state escaped its active incident" }
                require(special.points.size <= 256 && special.plots.size <= MAX_FARM_SPECIAL_PLOTS) {
                    "Farm special incident state is unbounded"
                }
                special.points.forEach(::validatePoint)
                special.plots.forEach(::validatePlot)
                special.crop?.let { require(CONTENT_ID.matches(it)) { "Farm special incident crop is invalid" } }
                require(special.solution.all { it in special.points.indices } && special.active.all { it in special.points.indices }) {
                    "Farm channel state references an unknown segment"
                }
                when (farm.incidentType) {
                    FarmIncidentType.GIANT_CROP -> require(special.points.size == 1 && special.crop != null) {
                        "Farm giant crop state is incomplete"
                    }
                    FarmIncidentType.CHANNELS -> require(special.points.size in 3..128) {
                        "Farm channel state is incomplete"
                    }
                    FarmIncidentType.NIGHT_SHIFT -> require(special.plots.isNotEmpty()) {
                        "Farm night shift state is incomplete"
                    }
                    FarmIncidentType.MARKET -> require(special.plots.isNotEmpty() && special.crop != null) {
                        "Farm market state is incomplete"
                    }
                    FarmIncidentType.BIRDS -> require(special.plots.isNotEmpty()) {
                        "Farm bird state is incomplete"
                    }
                    FarmIncidentType.FOOD_DELIVERY -> require(
                        special.points.isEmpty() && special.plots.isEmpty() && special.routeName != null &&
                            farm.incidentRequired in 2..512,
                    ) { "Farm food delivery state is incomplete" }
                    FarmIncidentType.BARN_FIRE -> require(
                        special.points.size in 1..256 && special.plots.isEmpty() && special.crop == null &&
                            special.active.isNotEmpty() &&
                            special.active.size + farm.incidentProgress <= farm.incidentRequired &&
                            farm.incidentRequired == special.points.size,
                    ) { "Farm barn fire state is incomplete" }
                    FarmIncidentType.BOAR_BREAKOUT -> require(
                        special.points.isNotEmpty() && special.points.size == special.plots.size,
                    ) { "Farm boar breakout state is incomplete" }
                    FarmIncidentType.TORNADO -> require(
                        special.points.size in 1..32 && special.plots.isEmpty() && special.crop == null &&
                            farm.incidentRequired in 10..180,
                    ) { "Farm tornado state is incomplete" }
                    FarmIncidentType.RIVAL_RAID -> require(
                        special.points.size == 2,
                    ) { "Farm rival raid state is incomplete" }
                    else -> error("Farm special incident state has an invalid type")
                }
                require(special.marketDeadlineAt >= 0 && special.marketOfferDeadlineAt >= 0) {
                    "Farm market deadline is invalid"
                }
                if (farm.incidentType != FarmIncidentType.MARKET) {
                    require(!special.marketAccepted && special.marketDeadlineAt == 0L && special.marketOfferDeadlineAt == 0L) {
                        "Non-market farm incident contains market state"
                    }
                } else if (special.marketAccepted) {
                    require(special.marketOfferDeadlineAt == 0L) { "Accepted market still awaits an answer" }
                } else {
                    require(special.marketDeadlineAt == 0L) { "Pending farm market has a harvest deadline" }
                }
            }
            farm.processing?.let { processing ->
                require(farm.phase == FarmPhase.INCIDENT && farm.incidentType == FarmIncidentType.PROCESSING) {
                    "Farm processing state escaped its active incident"
                }
                require(CONTENT_ID.matches(processing.crop)) { "Farm processing crop is invalid" }
                require(processing.crop == farm.incidentCrop) { "Farm processing crop does not match its incident" }
                require(processing.inputRequired in 1..16 && processing.inputLoaded in 0..processing.inputRequired) {
                    "Farm processing input progress is invalid"
                }
                require(processing.cyclesRequired in 1..32 && processing.cyclesCompleted in 0..processing.cyclesRequired) {
                    "Farm processing cycle progress is invalid"
                }
                require(processing.outputRequired in 1..16 && processing.outputDelivered in 0..processing.outputRequired) {
                    "Farm processing output progress is invalid"
                }
                require(processing.occupiedInputSlots.size == processing.inputLoaded) {
                    "Farm processing input slot progress is invalid"
                }
                require(processing.occupiedOutputSlots.size == processing.outputDelivered) {
                    "Farm processing output slot progress is invalid"
                }
                require(processing.completed == farm.incidentProgress && processing.required == farm.incidentRequired) {
                    "Farm processing totals do not match incident progress"
                }
                when (processing.stage) {
                    FarmProcessingStage.LOADING -> require(
                        processing.inputLoaded < processing.inputRequired &&
                            processing.cyclesCompleted == 0 && processing.outputDelivered == 0,
                    ) { "Farm processing loading stage is inconsistent" }
                    FarmProcessingStage.OPERATING -> require(
                        processing.inputLoaded == processing.inputRequired &&
                            processing.cyclesCompleted < processing.cyclesRequired && processing.outputDelivered == 0,
                    ) { "Farm processing operating stage is inconsistent" }
                    FarmProcessingStage.PACKING -> require(
                        processing.inputLoaded == processing.inputRequired &&
                            processing.cyclesCompleted == processing.cyclesRequired &&
                            processing.outputDelivered < processing.outputRequired,
                    ) { "Farm processing packing stage is inconsistent" }
                }
            }
            if (farm.incidentType == FarmIncidentType.PROCESSING && farm.phase == FarmPhase.INCIDENT) {
                require(farm.processing != null) { "Active farm processing state is incomplete" }
            } else {
                require(farm.processing == null) { "Inactive farm contains processing state" }
            }
            farm.frost?.let { frost ->
                require(farm.phase == FarmPhase.INCIDENT && farm.incidentType == FarmIncidentType.FROST) {
                    "Farm frost state escaped its active incident"
                }
                require(frost.campfires.size in 1..16 && frost.campfires.map { it.position }.distinct().size == frost.campfires.size) {
                    "Farm frost campfires are invalid"
                }
                frost.campfires.forEach { fire ->
                    validatePlot(fire.position)
                    require(fire.fuelUntil >= 0) { "Farm frost fuel deadline is invalid" }
                }
                require(frost.lastTickAt >= 0 && frost.coolingRemainderMillis >= 0) {
                    "Farm frost clock is invalid"
                }
            }
            if (farm.incidentType == FarmIncidentType.FROST && farm.phase == FarmPhase.INCIDENT) {
                require(farm.frost != null) { "Active farm frost state is incomplete" }
            } else {
                require(farm.frost == null) { "Inactive farm contains frost state" }
            }
            farm.tornado?.let { tornado ->
                require(farm.phase == FarmPhase.HARVESTING && farm.incidentType == null && farm.specialIncident == null) {
                    "Farm tornado overlay escaped harvesting"
                }
                require(tornado.points.size <= 32 && tornado.points.distinct().size == tornado.points.size) {
                    "Farm tornado overlay points are invalid"
                }
                require(tornado.durationSeconds in 10..180) { "Farm tornado overlay duration is invalid" }
                tornado.points.forEach(::validatePoint)
                require(tornado.elapsedSeconds in 0 until tornado.durationSeconds) {
                    "Farm tornado overlay progress is invalid"
                }
            }
            require(farm.specialDamagedCrops.size <= 4_096) { "Farm special crop damage is unbounded" }
            require(farm.specialDamagedCrops.distinctBy(FarmCropDamage::position).size == farm.specialDamagedCrops.size) {
                "Farm special crop damage contains duplicate plots"
            }
            farm.specialDamagedCrops.forEach { damage ->
                validatePlot(damage.position)
                require(CONTENT_ID.matches(damage.crop)) { "Farm special crop damage has an invalid crop" }
            }
            require(farm.rewardMoneyBonusPercent in 0..200) { "Farm reward money bonus is invalid" }
            farm.deliveryPosition?.let { position ->
                require(DomainIdentifiers.isWorld(position.world)) { "Farm delivery world is invalid" }
                require(listOf(position.x, position.y, position.z).all(Double::isFinite)) { "Farm delivery position is invalid" }
                require(position.x in -30_000_000.0..30_000_000.0 && position.z in -30_000_000.0..30_000_000.0) {
                    "Farm delivery position is outside the world border"
                }
                require(position.y in -2_048.0..2_048.0) { "Farm delivery height is invalid" }
            }
            require(farm.deliveredCrates.size <= 8 && farm.deliveredCrates.all { it in 0..7 }) {
                "Farm delivery crate state is invalid"
            }

            val worlds = buildSet {
                farm.preparationPatch.mapTo(this, FarmPlotPosition::world)
                farm.careTargets.mapTo(this) { it.position.world }
                farm.droughtPlots.mapTo(this, FarmPlotPosition::world)
                farm.droughtDamagedPlots.mapTo(this, FarmPlotPosition::world)
                farm.pestNests.mapTo(this) { it.position.world }
                farm.pestDamagedCrops.mapTo(this) { it.position.world }
                farm.diseaseDamagedCrops.orEmpty().mapTo(this) { it.position.world }
                farm.specialIncident?.points?.mapTo(this) { it.world }
                farm.specialIncident?.plots?.mapTo(this, FarmPlotPosition::world)
                farm.tornado?.points?.mapTo(this) { it.world }
                farm.frost?.campfires?.mapTo(this) { it.position.world }
                farm.specialDamagedCrops.mapTo(this) { it.position.world }
                farm.deliveryPosition?.world?.let(::add)
            }
            require(worlds.size <= 1) { "Farm shift crosses worlds" }
            if (farm.phase == FarmPhase.IDLE) {
                require(
                    farm.orderId == null && farm.progress.isEmpty() && farm.preparationPatch.isEmpty() &&
                        farm.preparationCrop == null && !farm.preparationReleased && farm.careType == null &&
                        farm.careTargets.isEmpty() && farm.incidentCrop == null && farm.incidentType == null &&
                        farm.incidentProgress == 0 && farm.incidentRequired == 0 && !farm.incidentResolved &&
                        farm.incidentsResolved == 0 && farm.harvestCheckpoint == 0 && farm.harvestMilestone == 0 &&
                        farm.droughtPlots.isEmpty() && farm.droughtDamagedPlots.isEmpty() &&
                        !farm.pestNestsInitialized && farm.pestNests.isEmpty() && farm.pestAlive == 0 &&
                        farm.pestDamagedCrops.isEmpty() && farm.specialIncident == null && farm.frost == null &&
                        farm.tornado == null &&
                        farm.diseaseDamagedCrops.orEmpty().isEmpty() &&
                        farm.specialDamagedCrops.isEmpty() && farm.rewardMoneyBonusPercent == 0 &&
                        farm.deliveryPosition == null && farm.deliveredCrates.isEmpty() &&
                        farm.startedAt == 0L && farm.cooldownEndsAt == 0L && farm.contributors.isEmpty() &&
                        farm.outcome == ShiftOutcome.NONE,
                ) { "Idle farm state contains an active shift" }
            } else {
                require(farm.orderId != null) { "Active farm state has no order" }
            }
            if (farm.phase == FarmPhase.INCIDENT) {
                val incidentIdentityComplete = farm.incidentCrop != null || farm.specialIncident != null ||
                    farm.frost != null || farm.processing != null
                // After the last shovel hit, the water still has to reach the end before the incident resolves.
                val channel = farm.specialIncident
                val awaitingFlow = farm.incidentType == FarmIncidentType.CHANNELS &&
                    channel?.routeName == FARM_CHANNEL_ROUTE_NAME &&
                    farm.incidentProgress == farm.incidentRequired && channel.points.size == farm.incidentRequired &&
                    channel.solution.size == channel.points.size && channel.active.isNotEmpty() &&
                    channel.active.size == FarmSpecialIncidentEngine.channelFlowProgress(channel.active, channel.points.size)
                require(
                    incidentIdentityComplete && farm.incidentRequired > 0 &&
                        (farm.incidentProgress < farm.incidentRequired || awaitingFlow) && !farm.incidentResolved,
                ) { "Active farm incident state is incomplete" }
            }
            if (farm.phase == FarmPhase.COOLDOWN) {
                require(farm.outcome == ShiftOutcome.COMPLETED && farm.cooldownEndsAt > 0) { "Farm cooldown state is incomplete" }
            } else {
                require(farm.outcome == ShiftOutcome.NONE) { "Active farm outcome is inconsistent" }
            }
        }

        private fun validateMine(mine: MineShiftState) {
            validateSequenceAndTimes(mine.sequence, mine.startedAt, mine.cooldownEndsAt)
            validateMineCrystal(mine)
            require(mine.incident?.working == null || mine.incident.expedition == null) {
                "Mine incident cannot carry both lateral-working and expedition state"
            }
            mine.incident?.working?.let { working ->
                working.validate()
                require(ru.ruscrafting.farms.domain.MineWorkingEngine.supports(mine.incident.type)) {
                    "Lateral working state belongs to an incompatible mine incident"
                }
            }
            mine.incident?.expedition?.let { expedition ->
                expedition.validate()
                require(MineExpeditionEngine.supports(mine.incident.type)) {
                    "Expedition state belongs to an incompatible mine incident"
                }
                require(mine.incident.required == MineExpeditionEngine.required(mine.incident.type)) {
                    "Expedition incident required count is inconsistent"
                }
                require(mine.incident.progress == MineExpeditionEngine.progress(mine.incident.type, expedition)) {
                    "Expedition incident progress is inconsistent"
                }
            }
            require(
                mine.cart in 0..100_000 && mine.supports in 0..32 && mine.prospected in 0..100_000 &&
                    mine.mined in 0..100_000 && mine.loaded in 0..100_000 && mine.routeIndex in 0..100_000 &&
                    mine.minedByMaterial.size <= 64 && mine.minedByMaterial.keys.all(CONTENT_ID::matches) &&
                    mine.minedByMaterial.values.all { it in 0..100_000 },
            ) { "Mine progress is invalid" }
            validateContributors(mine.contributors)
            when (mine.phase) {
                MinePhase.IDLE -> require(
                    mine.cart == 0 && mine.supports == 0 && mine.prospected == 0 && mine.mined == 0 &&
                        mine.loaded == 0 && mine.routeIndex == 0 && !mine.hazardResolved &&
                        mine.contributors.isEmpty() && mine.outcome == ShiftOutcome.NONE,
                ) { "Idle mine state contains an active shift" }
                MinePhase.HAZARD -> require(!mine.hazardResolved) { "Active mine hazard is already marked resolved" }
                MinePhase.EXTRACTION, MinePhase.COOLDOWN -> require(mine.orderId != null || mine.hazardResolved) {
                    "Legacy mine reached extraction before resolving its hazard"
                }
                MinePhase.INCIDENT -> require(mine.incident != null && mine.resumePhase != null) {
                    "Mine incident state is incomplete"
                }
                MinePhase.PROSPECTING, MinePhase.MINING, MinePhase.LOADING -> Unit
            }
            if (mine.phase == MinePhase.COOLDOWN) {
                require(mine.outcome == ShiftOutcome.COMPLETED && mine.cooldownEndsAt > 0) { "Mine cooldown state is incomplete" }
            } else {
                require(mine.outcome == ShiftOutcome.NONE) { "Active mine outcome is inconsistent" }
            }
        }

        private fun validateStats(stats: PlayerActivityStats) {
            val activities = ActivityKind.entries.toSet()
            val weekly = stats.weeklyContributions.orEmpty()
            require(
                stats.contributions.size <= activities.size && stats.completedShifts.size <= activities.size &&
                    weekly.size <= activities.size && stats.contributions.keys.all(activities::contains) &&
                    stats.completedShifts.keys.all(activities::contains) && weekly.keys.all(activities::contains),
            ) {
                "Player activity statistics contain unknown entries"
            }
            require(stats.contributions.values.all { it >= 0 }) { "Negative contribution" }
            require(stats.jobBoosts.orEmpty().all { (kind, boost) ->
                kind in activities && (stats.contributions[kind] ?: 0L) > 0 && boost.valid()
            }) { "Invalid worksite job boost" }
            require(stats.completedShifts.values.all { it >= 0 }) { "Negative completion count" }
            require(stats.farmIntroductionEventId?.matches(INTRODUCTION_EVENT_ID) != false) { "Invalid farm introduction receipt" }
            require(weekly.values.all { it.weekStartEpochDay in 0..4_000_000 && it.contribution >= 0 }) {
                "Invalid weekly contribution"
            }
        }

        private fun validateFarmReward(reward: PendingFarmReward) {
            require(REWARD_ID.matches(reward.id)) { "Pending farm reward id is invalid" }
            require(ZONE_ID.matches(reward.zoneId) && reward.id == "${reward.zoneId}:${reward.sequence}:${reward.playerId}") {
                "Pending farm reward identity is inconsistent"
            }
            require(reward.sequence in 0 until Long.MAX_VALUE && reward.contribution > 0) {
                "Pending farm reward sequence or contribution is invalid"
            }
            require(reward.experience in 0..WorksiteJobBoost.MAX_EXPERIENCE && reward.moneyCents >= 0L) {
                "Pending farm reward amount is outside supported bounds"
            }
            require(reward.workerBonusCents in 0..MAX_ENTERPRISE_MONEY_CENTS && reward.workerBonusCents <= reward.moneyCents) {
                "Farm worker bonus is outside supported bounds or exceeds its frozen payment"
            }
            require(reward.moneyCents - reward.workerBonusCents in 0..WorksiteJobBoost.MAX_ORDINARY_CENTS) {
                "Ordinary farm money reward is outside supported bounds"
            }
            require(reward.items.size <= 128 && reward.items.all { item ->
                CONTENT_ID.matches(item.material) && item.amount in 1..2_304
            }) { "Pending farm reward items are invalid" }
            require(reward.fixedItemUnits in 0..reward.items.sumOf { it.amount }) {
                "Pending farm reward fixed item count is invalid"
            }
            require(reward.commands.size <= 32 && reward.commands.all { command ->
                command.length in 1..1_024 && '\n' !in command && '\r' !in command
            }) { "Pending farm reward commands are invalid" }
            require(reward.bundleIds.size <= 4 && reward.bundleIds.all(ZONE_ID::matches)) {
                "Pending farm reward bundle ids are invalid"
            }
        }

        private fun validateContributors(contributors: Map<java.util.UUID, Int>) {
            require(contributors.size <= MAX_ZONE_CONTRIBUTORS) { "Shift contributor state is unbounded" }
            require(contributors.values.all { it > 0 }) { "Shift contribution is invalid" }
        }

        private fun validateSequenceAndTimes(sequence: Long, vararg times: Long) {
            require(sequence in 0 until Long.MAX_VALUE) { "Shift sequence is invalid" }
            require(times.all { it >= 0 }) { "Shift timestamp is negative" }
        }

        private fun validatePlot(plot: FarmPlotPosition) {
            require(DomainIdentifiers.isWorld(plot.world)) { "Farm plot world is invalid" }
            require(plot.x in -30_000_000..30_000_000 && plot.z in -30_000_000..30_000_000) {
                "Farm plot position is outside the world border"
            }
            require(plot.y in -4_096..4_096) { "Farm plot height is invalid" }
        }

        private fun validatePoint(point: FarmPointPosition) {
            require(DomainIdentifiers.isWorld(point.world)) { "Farm point world is invalid" }
            require(listOf(point.x, point.y, point.z).all(Double::isFinite)) { "Farm point coordinates are invalid" }
            require(point.x in -30_000_000.0..30_000_000.0 && point.z in -30_000_000.0..30_000_000.0) {
                "Farm point is outside the world border"
            }
            require(point.y in -2_048.0..2_048.0 && point.yaw.isFinite() && point.pitch.isFinite() && point.pitch in -90f..90f) {
                "Farm point rotation or height is invalid"
            }
        }

        val REWARD_ID = Regex("[a-z0-9_-]{1,48}:[0-9]{1,19}:[0-9a-f-]{36}")
        val REWARD_CLAIM_KEY = Regex("[a-z0-9_-]{1,48}:[0-9a-f-]{36}")
    }
}
