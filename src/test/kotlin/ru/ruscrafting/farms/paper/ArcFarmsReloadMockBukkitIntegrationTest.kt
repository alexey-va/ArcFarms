package ru.ruscrafting.farms.paper

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import io.mockk.verifyOrder
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Horse
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.persistence.PersistentDataType
import ru.arc.config.Config
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import ru.ruscrafting.farms.domain.ArcFarmsState
import ru.ruscrafting.farms.domain.FarmDeliveryRoute
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmRouteState
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.farm.FarmComponentGraph
import ru.ruscrafting.farms.paper.fixtures.awaitFarmsCondition
import ru.ruscrafting.farms.paper.fixtures.awaitFarmsReady
import ru.ruscrafting.farms.paper.fixtures.awaitFarmsReload
import ru.ruscrafting.farms.paper.fixtures.awaitFarmsStorageIdle
import ru.ruscrafting.farms.paper.fixtures.drainFarmsPlugin
import ru.ruscrafting.farms.paper.fixtures.mockFarmPacketTextDisplay
import ru.ruscrafting.farms.paper.lumber.LumbermillVersionedModule
import ru.ruscrafting.farms.paper.platform.PaperFarmMobDespawnPolicy
import ru.ruscrafting.farms.paper.platform.PaperFarmRouteChunkLoader
import ru.ruscrafting.farms.paper.platform.PaperFarmTextDisplayRenderer
import ru.ruscrafting.farms.paper.worksite.WorksitePlayerReleaseReason
import ru.ruscrafting.farms.persistence.ArcFarmsStateRepository
import ru.ruscrafting.farms.persistence.FarmRouteRepository
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/** Exercises the real plugin command -> config -> ArcFarmsService.reload lifecycle. */
class ArcFarmsReloadMockBukkitIntegrationTest : FunSpec({
    listOf(
        "reload waits for the replacement sawmill to commit before reporting success" to false,
        "an unconfirmed replacement sawmill write stops the service instead of completing reload" to true,
    ).forEach { (scenario, failWrite) ->
        test(scenario) {
            withSawmill { paper, plugin, service ->
                val receipt = CompletableFuture<Unit>()
                val rewards = (privateProperty(service, "farm") as FarmComponentGraph).rewards
                mockkObject(rewards)
                var swapping = false
                val writes = mutableListOf<ArcFarmsState>()
                val repository = privateProperty(service, "stateRepository") as ArcFarmsStateRepository
                mockkObject(repository)
                every { repository.saveAsync(any()) } answers {
                    // Keep the original snapshot durable. Hold only the new generation.
                    if (!swapping) callOriginal() else {
                        writes += firstArg<ArcFarmsState>()
                        receipt
                    }
                }
                val candidate = ArcFarmsConfig.load(plugin.dataFolder.toPath())
                val reload = service.reload(candidate) { swapping = true }
                try {
                    paper.awaitFarmsCondition("replacement sawmill save") { writes.isNotEmpty() || reload.isDone }
                    paper.performTicks(2)
                    if (reload.isCompletedExceptionally) reload.join()
                    writes.size shouldBe 1
                    val sawmill = privateProperty(service, "lumbermillModule") as LumbermillVersionedModule
                    sawmill.states().size shouldBe 1
                    writes.single().lumbermills shouldBe sawmill.states()
                    service.sawmillSnapshot()["pending"] shouldBe true
                    verify(exactly = 0) { rewards.deliverPending(any<Collection<Player>>()) }
                    reload.isDone shouldBe false
                } finally {
                    swapping = false
                    // Complete from a worker, like the file writer, even if an assertion fails.
                    CompletableFuture.runAsync {
                        if (failWrite) receipt.completeExceptionally(IllegalStateException("fixture write failed"))
                        else receipt.complete(Unit)
                    }
                }
                paper.awaitFarmsCondition("reload result") { reload.isDone }
                if (failWrite) {
                    val failure = reload.handle { _, error -> error }.join()
                    generateSequence(failure) { it.cause }.any { it is ArcFarmsAmbiguousLiveReloadException } shouldBe true
                    service.isOperational() shouldBe false
                } else {
                    reload.join()
                    service.sawmillSnapshot()["pending"] shouldBe false
                    service.isOperational() shouldBe true
                }
                paper.performTicks(2)
                verify(exactly = if (failWrite) 0 else 1) { rewards.deliverPending(any<Collection<Player>>()) }
            }
        }
    }

    test("a failed activation restores the previous generation without writing the rejected one") {
        withSawmill { paper, plugin, service ->
            val previous = privateProperty(service, "settings") as ArcFarmsConfig
            val candidate = ArcFarmsConfig.load(plugin.dataFolder.toPath())
            val registry = privateProperty(service, "worksites") as WorksiteModuleRegistry
            val repository = privateProperty(service, "stateRepository") as ArcFarmsStateRepository
            val published = mutableListOf<ArcFarmsConfig>()
            val rejected = IllegalStateException("activation refused after sawmill startup")
            var candidateWrites = 0
            mockkObject(registry, repository)
            every { registry.activateLoadedState() } answers {
                callOriginal()
                if (published.last() === candidate) throw rejected
            }
            every { repository.saveAsync(any()) } answers {
                if (published.lastOrNull() === candidate) candidateWrites++
                callOriginal()
            }
            val reload = service.reload(candidate) { published += it }
            paper.awaitFarmsCondition("rollback") { reload.isDone }
            val failure = reload.handle { _, error -> error }.join()
            generateSequence(failure) { it.cause }.any { it === rejected } shouldBe true
            published shouldBe listOf(candidate, previous)
            candidateWrites shouldBe 0
            service.isOperational() shouldBe true
            paper.awaitFarmsCondition("restored sawmill") { service.sawmillSnapshot()["pending"] == false }
        }
    }

    test("food delivery runtime, participant gear and HUD survive hot reload") {
        val paper = MockBukkitTestRuntime.open()
        try {
            paper.installArcSidebarHost()
            val world = paper.server.addSimpleWorld("sp11")
            paper.server.addSimpleWorld("world")
            paper.server.addSimpleWorld("rc_atelier_cedar_sawmill")
            val plugin = paper.server.pluginManager.loadPlugin(ArcFarmsPlugin::class.java) as ArcFarmsPlugin
            prepareReloadData(plugin.dataFolder.toPath())
            seedFoodDelivery(plugin.dataFolder.toPath())
            world.getChunkAt(12, 28).load()
            for (x in 195..210) for (z in 450..456) world.getBlockAt(x, 48, z).type = Material.STONE
            mockkConstructor(FarmContractSceneManager::class)
            every { anyConstructed<FarmContractSceneManager>().ensure(any()) } just Runs
            mockkObject(PaperFarmMobDespawnPolicy)
            every { PaperFarmMobDespawnPolicy.setRemoveWhenFarAway(any(), any()) } just Runs
            mockkObject(PaperFarmRouteChunkLoader)
            every { PaperFarmRouteChunkLoader.retain(any(), any()) } returns true
            every { PaperFarmRouteChunkLoader.release(any(), any()) } just Runs
            mockkObject(PaperFarmTextDisplayRenderer)
            every { PaperFarmTextDisplayRenderer.render(any(), any(), any()) } just Runs
            mockkConstructor(PaperPacketDisplays::class)
            every { anyConstructed<PaperPacketDisplays>().spawnText(any(), any()) } answers {
                mockFarmPacketTextDisplay(firstArg())
            }
            every { anyConstructed<PaperPacketDisplays>().spawnBlock(any(), any()) } answers {
                val at = firstArg<Location>().clone()
                mockk<PacketBlockDisplay>(relaxed = true) {
                    every { location } returns at
                    every { isValid } returns true
                }
            }
            paper.server.pluginManager.enablePlugin(plugin)
            paper.awaitFarmsReady(plugin)

            val participant = paper.addPlayer("RouteDriver")
            participant.isOp = true
            participant.teleport(Location(world, 201.0, 49.0, 453.0))
            paper.performTicks(25)

            val service = privateProperty(plugin, "service") as ArcFarmsService
            val registry = privateProperty(service, "worksites") as WorksiteModuleRegistry
            mockkObject(registry)
            val runtimeBefore = runtime(service)
            val stateBefore = privateProperty(runtimeBefore, "state") as FarmShiftState
            stateBefore.phase shouldBe FarmPhase.INCIDENT
            stateBefore.incidentType shouldBe FarmIncidentType.FOOD_DELIVERY
            val horse = world.entities.filterIsInstance<Horse>().single()
            val mount = PlayerInteractEntityEvent(participant, horse, org.bukkit.inventory.EquipmentSlot.HAND)
            service.onInteractEntityLowest(mount)
            service.onInteractEntity(mount)
            paper.performTicks(2)
            horse.passengers.singleOrNull() shouldBe participant
            // MockBukkit does not retain Paper's item_model. Check the real ownership and selected slot.
            val rifle = participant.inventory.itemInMainHand
            rifle.type shouldBe Material.PAPER
            @Suppress("DEPRECATION")
            rifle.itemMeta.hasCustomModelData() shouldBe false
            rifle.itemMeta.persistentDataContainer.get(
                NamespacedKey(plugin, "farm_food_rifle_owner"), PersistentDataType.STRING,
            ) shouldBe "communal_farm:${stateBefore.sequence}:${participant.uniqueId}"

            val horseId = horse.uniqueId
            val progressBefore = stateBefore.incidentProgress
            val gearBefore = participant.inventory.contents.map { it?.clone() }
            val speedBefore = horse.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED)?.baseValue
            val periodicBefore = (privateProperty(service, "periodicTaskSupervisor") as RuntimeTaskSupervisor).trackedCount()
            var staleLifecycleCallbackRan = false
            var activeGameplayDelayRan = false
            val lifecycleSupervisor = privateProperty(service, "lifecycleTaskSupervisor") as RuntimeTaskSupervisor
            val predecessorToken = lifecycleSupervisor.token()
            (privateProperty(service, "gameplayTaskSupervisor") as RuntimeTaskSupervisor).runLater(10L) {
                activeGameplayDelayRan = true
            }

            val configPath = plugin.dataFolder.toPath().resolve("config.yml")
            val config = YamlConfiguration.loadConfiguration(configPath.toFile())
            config.set("farm-zones.communal_farm.route-delivery.horse-speed", 0.31)
            config.save(configPath.toFile())
            // ServerMock leaves an unopened view without a top inventory. Paper always
            // supplies one; use an unrelated open inventory for the redraw traversal.
            participant.openInventory(paper.server.createInventory(null, 9))
            setLocaleValue(plugin.dataFolder.toPath(), "scoreboard.title", "<green>Reloaded farm</green>")
            Config(plugin.dataFolder.toPath(), "lang/ru.yml").stringOrNull("scoreboard.title") shouldBe "<green>Reloaded farm</green>"
            participant.performCommand("arcfarms reload") shouldBe true
            paper.awaitFarmsReload(plugin)
            paper.performTicks(22)
            val reloadMessages = generateSequence { participant.nextComponentMessage() }
                .map(PlainTextComponentSerializer.plainText()::serialize).toList()
            val expectedReloadMessage = PlainTextComponentSerializer.plainText()
                .serialize((privateProperty(plugin, "locale") as ArcFarmsLocale).render(MessageKey.RELOAD_OK))
            withClue(reloadMessages) { reloadMessages.contains(expectedReloadMessage) shouldBe true }

            verifyOrder {
                registry.releasePlayer(participant, WorksitePlayerReleaseReason.RELOAD)
                registry.beforeReload("reload")
            }
            val runtimeAfter = runtime(service)
            runtimeAfter shouldBe runtimeBefore
            val stateAfter = privateProperty(runtimeAfter, "state") as FarmShiftState
            stateAfter.phase shouldBe FarmPhase.INCIDENT
            stateAfter.incidentType shouldBe FarmIncidentType.FOOD_DELIVERY
            stateAfter.incidentProgress shouldBe progressBefore
            stateAfter.specialIncident?.routeName shouldBe "main"
            val horseAfter = world.entities.filterIsInstance<Horse>().single()
            horseAfter.uniqueId shouldBe horseId
            horseAfter.passengers.singleOrNull() shouldBe participant
            participant.inventory.contents.map { it?.clone() } shouldBe gearBefore
            // Disk preparation may take more than ten ticks while the old generation
            // remains valid. Deliver its captured callback after the actual swap.
            lifecycleSupervisor.runSync(predecessorToken) { staleLifecycleCallbackRan = true } shouldBe null
            staleLifecycleCallbackRan shouldBe false
            activeGameplayDelayRan shouldBe true
            privateProperty(runtimeAfter, "settings").let { zoneSettings ->
                privateProperty(zoneSettings, "routeDelivery")
                    .let { privateProperty(it, "horseSpeed") as Double } shouldBe 0.31
            }
            horseAfter.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED)?.baseValue shouldNotBe speedBefore
            horseAfter.getAttribute(org.bukkit.attribute.Attribute.MOVEMENT_SPEED)?.baseValue shouldBe 0.31
            (privateProperty(service, "periodicTaskSupervisor") as RuntimeTaskSupervisor).trackedCount() shouldBe periodicBefore
            val publishedLocale = privateProperty(plugin, "locale") as ArcFarmsLocale
            Config(plugin.dataFolder.toPath(), "lang/ru.yml").stringOrNull("scoreboard.title") shouldBe "<green>Reloaded farm</green>"
            PlainTextComponentSerializer.plainText().serialize(publishedLocale.render(MessageKey.FARM_SCOREBOARD_TITLE)) shouldBe "Reloaded farm"
            service.farmScoreboardTitle(participant.uniqueId) shouldBe "§aReloaded farm"

            val locale = privateProperty(plugin, "locale") as ArcFarmsLocale
            val plain = PlainTextComponentSerializer.plainText()
            val acceptedLocale = plain.serialize(locale.render(MessageKey.RELOAD_OK))
            Config(plugin.dataFolder.toPath(), "lang/ru.yml").also { russian ->
                russian.setString(MessageKey.RELOAD_OK.path, "<red>Не публиковать</red>")
                russian.saveStrict()
            }
            setLocaleValue(plugin.dataFolder.toPath(), "scoreboard.title", "<red>Rejected farm</red>")
            YamlConfiguration.loadConfiguration(configPath.toFile()).also { rejected ->
                rejected.set("farm-zones.communal_farm.bounds.min", listOf(186, 35, 420))
                rejected.save(configPath.toFile())
            }

            participant.performCommand("arcfarms reload") shouldBe true
            paper.awaitFarmsReload(plugin)
            paper.performTicks(2)

            plain.serialize(locale.render(MessageKey.RELOAD_OK)) shouldBe acceptedLocale
            runtime(service) shouldBe runtimeBefore
            world.entities.filterIsInstance<Horse>().single().uniqueId shouldBe horseId
            horseAfter.passengers.singleOrNull() shouldBe participant
            service.farmScoreboardTitle(participant.uniqueId) shouldBe "§aReloaded farm"
        } finally {
            paper.use {
                try { it.drainFarmsPlugin() } finally { unmockkAll() }
            }
        }
    }
})

private fun withSawmill(test: (MockBukkitTestRuntime, ArcFarmsPlugin, ArcFarmsService) -> Unit) {
    val paper = MockBukkitTestRuntime.open()
    try {
        paper.installArcSidebarHost()
        paper.server.addSimpleWorld("sp11")
        paper.server.addSimpleWorld("world")
        paper.server.addSimpleWorld("rc_atelier_cedar_sawmill")
        val plugin = paper.server.pluginManager.loadPlugin(ArcFarmsPlugin::class.java) as ArcFarmsPlugin
        prepareReloadData(plugin.dataFolder.toPath())
        mockkConstructor(FarmContractSceneManager::class)
        every { anyConstructed<FarmContractSceneManager>().ensure(any()) } just Runs
        paper.server.pluginManager.enablePlugin(plugin)
        paper.awaitFarmsReady(plugin)
        val service = privateProperty(plugin, "service") as ArcFarmsService
        paper.awaitFarmsCondition("initial sawmill commit") { service.sawmillSnapshot()["pending"] == false }
        // Startup also schedules a reward replay for the next tick.
        paper.performTicks(2)
        paper.awaitFarmsStorageIdle(plugin)
        test(paper, plugin, service)
    } finally {
        paper.use {
            try { it.drainFarmsPlugin() } finally { unmockkAll() }
        }
    }
}

private fun setLocaleValue(dataRoot: Path, path: String, value: String) {
    listOf("lang/ru.yml", "lang/en.yml").forEach { file ->
        Config(dataRoot, file).also { catalog ->
            catalog.setString(path, value)
            catalog.saveStrict()
        }
    }
}

private fun prepareReloadData(dataRoot: Path) {
    Files.createDirectories(dataRoot.resolve("lang"))
    listOf("lang/ru.yml", "lang/en.yml").forEach { name ->
        val input = requireNotNull(ArcFarmsReloadMockBukkitIntegrationTest::class.java.classLoader.getResourceAsStream(name))
        input.use { Files.copy(it, dataRoot.resolve(name)) }
    }
    val input = requireNotNull(ArcFarmsReloadMockBukkitIntegrationTest::class.java.classLoader.getResourceAsStream("config.yml"))
    val config = input.use { YamlConfiguration.loadConfiguration(InputStreamReader(it)) }
    config.set("network.enabled", false)
    config.set("ui.bossbars", true)
    config.set("ui.particles", false)
    config.set("ui.sounds", false)
    config.set("ui.farm-scoreboard.enabled", true)
    config.set("farm-zones.communal_farm.region", null)
    config.set("farm-zones.communal_farm.bounds.min", listOf(185, 35, 420))
    config.set("farm-zones.communal_farm.bounds.max", listOf(230, 80, 490))
    config.getConfigurationSection("mine-zones")?.getKeys(false).orEmpty().forEach { id ->
        config.set("mine-zones.$id.enabled", false)
    }
    config.save(dataRoot.resolve("config.yml").toFile())
}

private fun seedFoodDelivery(dataRoot: Path) {
    val stateRepository = ArcFarmsStateRepository(dataRoot)
    stateRepository.saveBlocking(
        ArcFarmsState(
            farms = mapOf(
                "communal_farm" to FarmShiftState(
                    phase = FarmPhase.INCIDENT,
                    sequence = 41,
                    orderId = "bakery_supply",
                    progress = mapOf("WHEAT" to 12, "BEETROOTS" to 4),
                    incidentCrop = "WHEAT",
                    incidentType = FarmIncidentType.FOOD_DELIVERY,
                    incidentProgress = 2,
                    incidentRequired = 12,
                    specialIncident = FarmSpecialIncidentState(routeName = "main"),
                    startedAt = 1,
                ),
            ),
        ),
    )
    stateRepository.close()

    val points = (0..11).map { index ->
        FarmPointPosition("sp11", 201.0 + index * 4.0, 49.0, 453.0)
    }
    FarmRouteRepository(dataRoot).also { repository ->
        repository.saveBlocking(FarmRouteState(routes = mapOf("communal_farm" to FarmDeliveryRoute(points))))
        repository.close()
    }
}

private fun runtime(service: ArcFarmsService): Any {
    val farm = privateProperty(service, "farm")
    val registry = privateProperty(farm, "runtimes")
    return requireNotNull(invoke(registry, "byId", "communal_farm"))
}

private fun privateProperty(target: Any, name: String): Any {
    var type: Class<*>? = target.javaClass
    while (type != null) {
        runCatching { type.getDeclaredField(name) }.getOrNull()?.let { field ->
            field.isAccessible = true
            return requireNotNull(field.get(target)) { "$name is null" }
        }
        type = type.superclass
    }
    error("No field $name on ${target.javaClass.name}")
}

private fun invoke(target: Any, name: String, vararg args: Any?): Any? {
    val method = target.javaClass.methods.firstOrNull { candidate ->
        candidate.name == name && candidate.parameterCount == args.size
    } ?: target.javaClass.declaredMethods.first { candidate ->
        candidate.name == name && candidate.parameterCount == args.size
    }.also { it.isAccessible = true }
    return method.invoke(target, *args)
}
