package ru.ruscrafting.farms.paper.farm.presentation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.Ageable
import org.bukkit.entity.Player
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.dungeons.api.CompassStrip
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.domain.FarmCareRole
import ru.ruscrafting.farms.domain.FarmCareTarget
import ru.ruscrafting.farms.domain.FarmCareType
import ru.ruscrafting.farms.domain.FarmCropDamage
import ru.ruscrafting.farms.domain.FarmIncidentType
import ru.ruscrafting.farms.domain.FarmPhase
import ru.ruscrafting.farms.domain.FarmPlotPosition
import ru.ruscrafting.farms.domain.FarmPointKind
import ru.ruscrafting.farms.domain.FarmPointPosition
import ru.ruscrafting.farms.domain.FarmShiftState
import ru.ruscrafting.farms.domain.FarmSpecialIncidentState
import ru.ruscrafting.farms.paper.ActivityBarKey
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.paper.farm.FarmPointProvider
import ru.ruscrafting.farms.paper.farm.care.FarmCareController
import ru.ruscrafting.farms.paper.farm.delivery.FarmDeliveryController
import ru.ruscrafting.farms.paper.farm.incident.special.FarmSpecialIncidentController
import ru.ruscrafting.farms.paper.fixtures.FarmIncidentScenarioFixture
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmBlockPassability
import ru.ruscrafting.farms.paper.fixtures.requiredMockBukkitScenario

class FarmCompassTest : FunSpec({
    test("the compass keeps the first farm row on entry, turns and a route starting between HUD passes") {
        requiredMockBukkitScenario { FarmIncidentScenarioFixture.open().use { f ->
            val audience = f.hudAudience()
            // PlayerMock stores bars in a HashSet. Record show order like the client's LinkedHashMap.
            val player = object : PlayerMock(f.paper.server, "CompassOrder") {
                val visible = linkedSetOf<BossBar>()
                var changes = 0
                override fun showBossBar(bar: BossBar) {
                    check(visible.add(bar))
                    changes++
                }
                override fun hideBossBar(bar: BossBar) {
                    check(visible.remove(bar))
                    changes++
                }
            }
            f.paper.server.addPlayer(player)
            val outside = BossBar.bossBar(Component.text("Other plugin"), 1f, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS)
            player.showBossBar(outside)
            fun objective() = mutableSetOf<ActivityBarKey>().also {
                audience.updateBar(player, "farm:field", Component.text("Crates"), 0.25f, BossBar.Color.PURPLE, it)
            }
            fun compass(expected: MutableSet<ActivityBarKey>, bearing: String) {
                audience.updateBar(player, "farm-compass:field", Component.text(bearing), 1f, BossBar.Color.WHITE, expected)
            }
            fun rows() = player.visible.map { PlainTextComponentSerializer.plainText().serialize(it.name()) }

            val entry = objective()
            val top = player.visible.last()
            compass(entry, "North")
            audience.reconcileBars(entry)
            rows() shouldBe listOf("Other plugin", "North", "Crates")
            val task = player.visible.last()
            player.visible.toList() shouldBe listOf(outside, top, task)
            task.progress() shouldBe 0.25f
            task.color() shouldBe BossBar.Color.PURPLE
            repeat(20) { compass(mutableSetOf(), "Heading $it") }
            audience.reconcileBars(objective().also { compass(it, "East") })
            rows() shouldBe listOf("Other plugin", "East", "Crates")
            player.changes shouldBe 3

            audience.reconcileBars(objective())
            player.visible.toList() shouldBe listOf(outside, task)
            compass(mutableSetOf(), "South")
            rows() shouldBe listOf("Other plugin", "South", "Crates")
            player.visible.elementAt(1) shouldBe task
            player.changes shouldBe 5
            audience.removePlayerBars(player)
            player.visible.toList() shouldBe listOf(outside)

            val burrow = mutableSetOf<ActivityBarKey>()
            compass(burrow, "Lair")
            audience.reconcileBars(burrow)
            rows() shouldBe listOf("Other plugin", "Lair")
            audience.hideAllBars()
            player.visible.toList() shouldBe listOf(outside)
        } }
    }

    test("late arrival points to the nearest intact block and turns without rescanning the sculpture") {
        compassScenario {
            every { special.giantTargets(runtime) } returns listOf(cell(20, 8), cell(18, 8))
            pulse() shouldBe setOf(hud, compassKey)
            last().contains('←') shouldBe true
            distance() shouldBe 10
            compass.refresh()
            rendered.size shouldBe 1
            player.teleport(Location(world, 8.5, 65.5, 8.5, -90f, 0f))
            compass.refresh()
            val strip = last().substringAfter('<').substringBefore('>')
            (strip.length < CompassStrip.WIDTH) shouldBe true
            strip[strip.length / 2] shouldBe '◇'
            verify(exactly = 1) { special.giantTargets(runtime) }
            every { special.giantTargets(runtime) } returns listOf(cell(20, 8))
            pulse()
            distance() shouldBe 12
            runtime.state = runtime.state.copy(phase = FarmPhase.HARVESTING)
            player.teleport(Location(world, 10.5, 65.5, 8.5))
            compass.refresh()
            rendered.size shouldBe 3
            pulse() shouldBe setOf(hud)
        }
    }

    test("compact bearings preserve the dungeon landmarks and fit a three-digit range at 320 GUI pixels") {
        compassScenario {
            runtime.region = CuboidActivityRegion(world, "wide_farm", CuboidBounds(0, 0, 0, 127, 128, 127))
            world.getChunkAt(6, 0).load()
            runtime.state = runtime.state.copy(specialIncident = FarmSpecialIncidentState(
                points = listOf(point(108, 8)), crop = "PUMPKIN",
            ))
            every { special.giantTargets(runtime) } returns listOf(cell(108, 8))
            for (yaw in listOf(0f, 27f, 90f, -54f, -57f, -90f, -123f, -127f, 177f)) {
                player.teleport(Location(world, 8.5, 65.5, 8.5, yaw, 0f))
                pulse() shouldBe setOf(hud, compassKey)
                val original = CompassStrip.render(yaw, -90.0, "◇", 0xffcf70)
                val landmarks = PlainTextComponentSerializer.plainText().serialize(original.textStrip()).replace(" ", "")
                last().substringBeforeLast(' ').replace(" ", "") shouldBe landmarks
                distance() shouldBe 100
                val width = last().fold(0) { total, glyph ->
                    total + when (glyph) {
                        ' ' -> 4
                        '<', '>' -> 5
                        '←', '→' -> 8
                        else -> 6
                    }
                }
                (width <= 320) shouldBe true
            }
        }
    }

    test("the last overhead stem or leaf remains locatable for all six giant crops") {
        compassScenario {
            // Directly under the crown but a little off its centre: turning left will not help.
            player.teleport(Location(world, 7.8, 65.5, 8.5))
            every { special.giantTargets(runtime) } returns listOf(cell(8, 8).copy(y = 69))
            for (crop in listOf("PUMPKIN", "MELON", "WHEAT", "POTATOES", "CARROTS", "BEETROOTS")) {
                runtime.state = runtime.state.copy(
                    incidentProgress = 84,
                    specialIncident = FarmSpecialIncidentState(points = listOf(point(8, 8)), crop = crop),
                )
                pulse() shouldBe setOf(hud, compassKey)
                last().contains('↑') shouldBe true
                distance() shouldBe 4
            }
            runtime.state = runtime.state.copy(incidentProgress = 85)
            pulse() shouldBe setOf(hud)
        }
    }

    test("a distant active anchor needs no forced chunk load and a missing loaded sculpture gets no stale pin") {
        compassScenario {
            every { special.giantTargets(runtime) } returns emptyList()
            runtime.state = runtime.state.copy(specialIncident = FarmSpecialIncidentState(
                points = listOf(point(54, 8)), crop = "PUMPKIN",
            ))
            pulse() shouldBe setOf(hud)
            world.unloadChunk(3, 0, true) shouldBe true
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 46
            world.isChunkLoaded(3, 0) shouldBe false
            runtime.state = runtime.state.copy(specialIncident = FarmSpecialIncidentState(
                points = listOf(point(54, 8).copy(world = "other")), crop = "PUMPKIN",
            ))
            pulse() shouldBe setOf(hud)
        }
    }

    test("the horse pin follows the live rig after dismount and disappears for the rider") {
        compassScenario {
            runtime.state = FarmShiftState(
                phase = FarmPhase.CARE, careType = FarmCareType.SEEDER,
                careTargets = listOf(FarmCareTarget(1, FarmCareRole.SEEDER_HORSE, point(10, 8), progress = 1)),
            )
            every { care.seederDestination(runtime, player) } returns Location(world, 8.5, 65.5, 23.5)
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 15
            every { care.seederDestination(runtime, player) } returns Location(world, 8.5, 65.5, 28.5)
            compass.refresh()
            distance() shouldBe 20
            every { care.seederDestination(runtime, player) } returns null
            pulse() shouldBe setOf(hud)
            runtime.state = runtime.state.copy(careType = FarmCareType.MOLES)
            pulse() shouldBe setOf(hud)
        }
    }

    test("no extra bar survives editing, revocation, zone departure, cleanup or an absent HUD") {
        compassScenario {
            every { special.giantTargets(runtime) } returns listOf(cell(18, 8))
            every { fixture.port.isAdminEditing(player) } returns true
            pulse() shouldBe setOf(hud)
            every { fixture.port.isAdminEditing(player) } returns false
            every { fixture.port.hasAccess(player, any()) } returns false
            pulse() shouldBe setOf(hud)
            every { fixture.port.hasAccess(player, any()) } returns true
            compass.update(listOf(runtime), mutableSetOf())
            rendered.size shouldBe 0
            pulse() shouldBe setOf(hud, compassKey)
            player.teleport(Location(world, 67.5, 65.5, 8.5))
            compass.refresh()
            rendered.size shouldBe 1
            pulse() shouldBe setOf(hud)
            player.teleport(Location(world, 8.5, 65.5, 8.5))
            pulse() shouldBe setOf(hud, compassKey)
            compass.clear()
            player.teleport(Location(world, 7.5, 65.5, 8.5))
            compass.refresh()
            rendered.size shouldBe 2
        }
    }

    test("only undug soil and unharvested mature night plots are actionable") {
        compassScenario {
            val near = cell(10, 8).copy(y = 64)
            val far = cell(18, 8).copy(y = 64)
            for (plot in listOf(near, far)) world.getBlockAt(plot.x, plot.y, plot.z).type = Material.DIRT
            runtime.state = runtime.state.copy(
                incidentType = FarmIncidentType.CHANNELS,
                specialIncident = FarmSpecialIncidentState(points = listOf(point(10, 8), point(18, 8)), solution = setOf(0)),
            )
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 10
            for (plot in listOf(near, far)) {
                world.getBlockAt(plot.x, plot.y, plot.z).type = Material.FARMLAND
                val wheat = world.getBlockAt(plot.x, plot.y + 1, plot.z)
                wheat.type = Material.WHEAT
                wheat.blockData = (wheat.blockData as Ageable).apply { age = maximumAge }
            }
            runtime.state = runtime.state.copy(
                incidentType = FarmIncidentType.NIGHT_SHIFT,
                specialIncident = FarmSpecialIncidentState(plots = listOf(near, far)),
                specialDamagedCrops = listOf(FarmCropDamage(near, "WHEAT")),
            )
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 10
            world.getBlockAt(far.x, far.y + 1, far.z).type = Material.AIR
            pulse() shouldBe setOf(hud)
        }
    }

    test("accepted market follows ripe managed wheat after the initial sample is exhausted") {
        compassScenario {
            val wrong = cell(9, 8).copy(y = 64)
            val growing = cell(10, 8).copy(y = 64)
            val patch = cell(12, 8).copy(y = 64)
            val indexed = cell(18, 8).copy(y = 64)
            for (plot in listOf(wrong, growing, patch, indexed)) {
                world.getBlockAt(plot.x, plot.y, plot.z).type = Material.FARMLAND
                val crop = world.getBlockAt(plot.x, plot.y + 1, plot.z)
                crop.type = if (plot == wrong) Material.CARROTS else Material.WHEAT
                crop.blockData = (crop.blockData as Ageable).apply { age = if (plot == growing) 1 else maximumAge }
            }
            every { index.beds(runtime.settings.id) } returns setOf(wrong, growing, indexed)
            runtime.state = runtime.state.copy(
                incidentType = FarmIncidentType.MARKET, incidentRequired = 256, incidentProgress = 128,
                preparationPatch = listOf(patch),
                specialIncident = FarmSpecialIncidentState(crop = "WHEAT", plots = listOf(wrong, growing), marketAccepted = true),
            )
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 4
            world.getBlockAt(patch.x, 65, patch.z).type = Material.AIR
            runtime.state = runtime.state.copy(incidentProgress = 129)
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 10
            world.getBlockAt(indexed.x, 65, indexed.z).type = Material.AIR
            runtime.state = runtime.state.copy(incidentProgress = 130)
            pulse() shouldBe setOf(hud)
        }
    }

    test("shield defense retires the previous bearing and never points at a pen or the barn") {
        compassScenario {
            every { special.giantTargets(runtime) } returns listOf(cell(18, 8))
            pulse() shouldBe setOf(hud, compassKey)
            runtime.state = runtime.state.copy(incidentType = FarmIncidentType.BOAR_BREAKOUT)
            player.teleport(player.location.apply { yaw = -90f })
            compass.refresh()
            rendered.size shouldBe 1
            pulse() shouldBe setOf(hud)
            verify(exactly = 0) { points.resolve(any(), any()) }
        }
    }

    test("each turn between HUD pulses reprojects the same objective through progress snapshots") {
        compassScenario {
            every { special.giantTargets(runtime) } returns listOf(cell(18, 8))
            pulse()
            for (step in 1..20) {
                runtime.state = runtime.state.copy(incidentProgress = step)
                player.teleport(player.location.apply { yaw = -100f + step })
                compass.refresh()
                rendered.size shouldBe step + 1
                last().contains('◇') shouldBe true
            }
            player.teleport(player.location.apply { pitch = 30f })
            compass.refresh()
            rendered.size shouldBe 21
            verify(exactly = 1) { special.giantTargets(runtime) }
        }
    }

    test("a turn shows several hive bearings and walking changes the nearest without a HUD pulse") {
        compassScenario {
            runtime.state = FarmShiftState(phase = FarmPhase.CARE, careType = FarmCareType.POLLINATION,
                careTargets = listOf(
                    FarmCareTarget(0, FarmCareRole.HIVE, point(4, 17), progress = 1),
                    FarmCareTarget(1, FarmCareRole.HIVE, point(13, 20)),
                    FarmCareTarget(2, FarmCareRole.FLOWER_PATCH, point(8, 9)),
                ))
            every { care.hasPollen(player, runtime) } returns false
            pulse() shouldBe setOf(hud, compassKey)
            last().contains('□') shouldBe true
            last().contains('○') shouldBe true
            distance() shouldBe 10
            player.teleport(Location(world, 13.5, 65.0, 20.5, 180f, 0f))
            compass.refresh()
            distance() shouldBe 0
            last().contains('○') shouldBe true
            every { care.hasPollen(player, runtime) } returns true
            compass.refresh()
            distance() shouldBe 12
            every { care.hasPollen(player, runtime) } returns false
            compass.refresh()
            distance() shouldBe 0
        }
    }

    test("distant saved mounds stay visible, completed entrances retire between pulses and the tunnel owns its compass") {
        compassScenario {
            runtime.state = FarmShiftState(phase = FarmPhase.CARE, careType = FarmCareType.MOLES,
                careTargets = listOf(
                    FarmCareTarget(0, FarmCareRole.MOLE_MOUND, point(10, 8)),
                    FarmCareTarget(1, FarmCareRole.MOLE_MOUND, point(54, 8)),
                ))
            world.unloadChunk(3, 0, true) shouldBe true
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 2
            val pending = runtime.state.careTargets
            runtime.state = runtime.state.copy(careTargets = listOf(pending.first().copy(progress = 1), pending.last()))
            compass.refresh()
            distance() shouldBe 46
            world.isChunkLoaded(3, 0) shouldBe false
            every { care.inBurrow(player) } returns true
            pulse() shouldBe setOf(hud)
        }
    }

    test("apples keep just their own glow, while normal planting and harvest still have directions") {
        compassScenario {
            runtime.state = FarmShiftState(phase = FarmPhase.CARE, careType = FarmCareType.APPLE_HARVEST,
                careTargets = listOf(FarmCareTarget(0, FarmCareRole.APPLE, point(13, 8))))
            targets.shared(runtime) shouldBe emptyList()
            pulse() shouldBe setOf(hud)
            val soil = cell(13, 8).copy(y = 64)
            world.getBlockAt(13, 64, 8).type = Material.FARMLAND
            runtime.state = FarmShiftState(phase = FarmPhase.PLANTING, tilledPlots = setOf(soil))
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 5
            val wheat = world.getBlockAt(13, 65, 8)
            wheat.type = Material.WHEAT
            wheat.blockData = (wheat.blockData as Ageable).apply { age = maximumAge }
            every { index.beds(any()) } returns setOf(soil)
            val order = runtime.orderList.first { "WHEAT" in it.required }
            runtime.state = FarmShiftState(phase = FarmPhase.HARVESTING, orderId = order.id)
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 5
            runtime.state = runtime.state.copy(progress = order.required)
            pulse() shouldBe setOf(hud)
        }
    }

    test("idle visitors see landmarks before any shift bar exists and lose them outside the farm") {
        compassScenario {
            runtime.state = FarmShiftState(phase = FarmPhase.IDLE)
            every { points.resolve(runtime, FarmPointKind.TRAVEL) } returns point(4, 17)
            every { points.resolve(runtime, FarmPointKind.RECEIVING) } returns point(14, 23)
            every { points.resolve(runtime, FarmPointKind.PERK_VENDOR) } returns point(8, 14)
            val expected = mutableSetOf<ActivityBarKey>()
            compass.update(listOf(runtime), expected)
            expected shouldBe setOf(compassKey)
            last().contains('★') shouldBe true
            last().contains('⚑') shouldBe true
            last().contains('□') shouldBe true
            distance() shouldBe 6
            player.teleport(Location(world, 65.5, 65.0, 9.5))
            expected.clear()
            compass.update(listOf(runtime), expected)
            expected shouldBe emptySet()
        }
    }

    test("only active barn fires appear and a newly extinguished hotspot drops immediately") {
        compassScenario {
            val event = FarmSpecialIncidentState(points = listOf(point(10, 8), point(18, 8)), active = setOf(0, 1))
            runtime.state = FarmShiftState(phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.BARN_FIRE,
                specialIncident = event)
            pulse() shouldBe setOf(hud, compassKey)
            distance() shouldBe 2
            runtime.state = runtime.state.copy(specialIncident = event.copy(active = setOf(1)))
            compass.refresh()
            distance() shouldBe 10
            verify(exactly = 0) { points.resolve(any(), any()) }
        }
    }

    test("pollen, crate and market decisions select the player's next action") {
        compassScenario {
            runtime.state = FarmShiftState(
                phase = FarmPhase.CARE, careType = FarmCareType.POLLINATION,
                careTargets = listOf(
                    FarmCareTarget(0, FarmCareRole.HIVE, point(23, 8), progress = 1),
                    FarmCareTarget(1, FarmCareRole.FLOWER_PATCH, point(9, 8), progress = 1),
                    FarmCareTarget(2, FarmCareRole.FLOWER_PATCH, point(12, 8)),
                ),
            )
            every { care.hasPollen(player, runtime) } returns false
            pulse()
            distance() shouldBe 15
            every { care.hasPollen(player, runtime) } returns true
            compass.refresh()
            distance() shouldBe 4
            every { care.hasPollen(player, runtime) } returns false
            compass.refresh()
            distance() shouldBe 15
            runtime.state = FarmShiftState(phase = FarmPhase.DELIVERY)
            every { delivery.uncarriedLocations(runtime) } returns listOf(Location(world, 14.5, 65.5, 8.5))
            every { delivery.isCarrying(runtime.settings.id, player.uniqueId) } returns false
            pulse()
            distance() shouldBe 6
            every { delivery.isCarrying(runtime.settings.id, player.uniqueId) } returns true
            every { points.resolve(runtime, FarmPointKind.RECEIVING) } returns point(20, 8)
            compass.refresh()
            distance() shouldBe 12
            compass.refresh()
            verify(exactly = 1) { points.resolve(runtime, FarmPointKind.RECEIVING) }
            every { delivery.isCarrying(runtime.settings.id, player.uniqueId) } returns false
            compass.refresh()
            distance() shouldBe 6
            runtime.state = FarmShiftState(
                phase = FarmPhase.INCIDENT, incidentType = FarmIncidentType.MARKET,
                specialIncident = FarmSpecialIncidentState(),
            )
            every { points.resolve(runtime, FarmPointKind.CUSTOMER) } returns point(16, 8)
            pulse()
            distance() shouldBe 8
            runtime.state = runtime.state.copy(specialIncident = FarmSpecialIncidentState(marketAccepted = true))
            pulse() shouldBe setOf(hud)
        }
    }
})

private fun compassScenario(checks: CompassScenario.() -> Unit) = requiredMockBukkitScenario {
    FarmIncidentScenarioFixture.open().use { CompassScenario(it).checks() }
}

private class CompassScenario(val fixture: FarmIncidentScenarioFixture) {
    val world = fixture.world
    val player = fixture.paper.addPlayer("CompassUser")
    val runtime = fixture.runtime(FarmShiftState(
        phase = FarmPhase.INCIDENT, sequence = 117, orderId = "harvest_festival",
        incidentType = FarmIncidentType.GIANT_CROP, incidentRequired = 85,
        specialIncident = FarmSpecialIncidentState(points = listOf(point(20, 8)), crop = "PUMPKIN"),
    ))
    val care = mockk<FarmCareController>()
    val delivery = mockk<FarmDeliveryController>()
    val special = mockk<FarmSpecialIncidentController>()
    val points = mockk<FarmPointProvider>()
    val index = mockk<ru.ruscrafting.farms.paper.FarmHarvestCropIndex>()
    val harvest = FarmHarvestGuidance(index)
    val targets = FarmGuidanceTargets(care, delivery, special, points, harvest, mockk(), mockk(),
        MockBukkitFarmBlockPassability)
    val compass = FarmCompass(fixture.port, fixture.port, targets)
    val hud = ActivityBarKey(player.uniqueId, "farm:${runtime.settings.id}")
    val compassKey = ActivityBarKey(player.uniqueId, "farm-compass:${runtime.settings.id}")
    val rendered = mutableListOf<String>()

    init {
        player.teleport(Location(world, 8.5, 65.5, 8.5))
        every { index.beds(any()) } returns emptySet()
        every { index.fixedCrops(any()) } returns emptySet()
        every { care.inBurrow(player) } returns false
        every { care.color(any()) } returns Color.fromRGB(0x87ceeb)
        every { fixture.port.updateBar(any(), any(), any(), any(), any(), any()) } answers {
            val key = ActivityBarKey(firstArg<Player>().uniqueId, secondArg<String>())
            arg<MutableSet<ActivityBarKey>>(5) += key
            val title = arg<Component>(2)
            val strip = title.children().filterIsInstance<TranslatableComponent>().single()
            strip.key() shouldBe "arc.ui.compass.strip"
            (strip.arguments()[1].value() as Component).font()?.asString() shouldBe "arc:compass"
            val fallback = title.children(title.children().map { if (it === strip) it.textStrip() else it })
            rendered += PlainTextComponentSerializer.plainText().serialize(fallback)
        }
    }

    fun pulse(): Set<ActivityBarKey> = mutableSetOf(hud).also { compass.update(listOf(runtime), it) }
    fun last(): String = rendered.last()
    fun distance(): Int = last().substringAfterLast(' ').toInt()
    fun point(x: Int, z: Int) = FarmPointPosition(world.name, x + 0.5, 65.0, z + 0.5)
    fun cell(x: Int, z: Int) = FarmPlotPosition(world.name, x, 65, z)
}

private fun Component.textStrip(): Component = (this as TranslatableComponent).arguments()[0].value() as Component
