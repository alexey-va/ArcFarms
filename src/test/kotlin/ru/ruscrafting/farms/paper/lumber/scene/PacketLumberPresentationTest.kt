package ru.ruscrafting.farms.paper.lumber.scene

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeInstance
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.SceneDisplayStyle
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.lumber.*
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.lumber.sawmill.CedarSawmillDisplays

class PacketLumberPresentationTest : FunSpec({
    test("a broad spruce fits the packet scene limit through the first cut, fall and pickup") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("lumber_packet_limit")
            val root = WorksitePosition(world.name, 104, 73, 212)
            fun block(x: Int, y: Int, z: Int, data: String) =
                LumberBlockSnapshot(root.copy(x = root.x + x, y = root.y + y, z = root.z + z), data)
            val logs = buildList {
                for (x in 0..1) for (z in 0..1) for (y in 0..18) add(block(x, y, z, "minecraft:spruce_log[axis=y]"))
            }
            val leaves = buildList {
                for (y in 5..14) for (x in -3..4) for (z in -3..4)
                    if (x !in 0..1 || z !in 0..1) add(block(x, y, z, "minecraft:spruce_leaves"))
            }
            val state = LumberState(roundId = 11, phase = LumberPhase.CHOPPING,
                tree = LumberTreeSnapshot(root, logs, leaves), completedRounds = 10)
            val presentation = PacketLumberPresentation(paper.createSimplePlugin("LumberFrameLimit"),
                mockk<PaperPacketDisplays>(relaxed = true), world.name, "arcfarms.use",
                LumberPose(world.name, 188.5, 73.0, 182.2), 5.5) {}
            try {
                val pages = mutableMapOf<String, Int>()
                for ((phase, hits) in listOf(LumberPhase.CHOPPING to 0, LumberPhase.CHOPPING to 1,
                    LumberPhase.FALLING to 5, LumberPhase.DELIMBING to 5, LumberPhase.LOADING_CART to 5)) {
                    val view = LumberVisualView(state.copy(phase = phase, chopHits = hits), 7, emptySet(), 0, 500)
                    val parts = LumberSceneGeometry.sample(view) +
                        LumberSceneGeometry.storedBoards(LumberPose(world.name, 188.5, 73.0, 182.2))
                    val frames = presentation.workpieceFrames(world, parts, view)
                    frames.values.flatMap { it.parts }.map { it.key }.sorted() shouldBe parts.map { it.id }.sorted()
                    for ((page, frame) in frames) for (part in frame.parts) {
                        pages.getOrPut(part.key) { page } shouldBe page
                    }
                }
                presentation.hide()
            } finally { presentation.cleanup("test") }
        }
    }

    test("masked trunk input follows the player's block reach to each visible face, including above the cut") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("lumber_reach")
            val player = paper.server.addPlayer()
            val root = WorksitePosition(world.name, 104, 73, 212)
            // This MockBukkit version omits BLOCK_INTERACTION_RANGE. Exercise the fallback and an override.
            val shortReach = mockk<Player> {
                every { eyeLocation } answers { player.eyeLocation }
                every { getAttribute(Attribute.BLOCK_INTERACTION_RANGE) } returns mockk<AttributeInstance> {
                    every { value } returns 2.0
                }
            }
            for (width in 1..2) {
                val logs = buildList {
                    for (x in 0 until width) for (z in 0 until width) for (y in 0 until 10 + x) {
                        add(LumberBlockSnapshot(root.copy(x = root.x + x, y = root.y + y, z = root.z + z), "minecraft:spruce_log[axis=y]"))
                    }
                }
                val targets = LumberChopGeometry.targets(LumberTreeSnapshot(root, logs, emptyList()))
                val controls = targets.flatMap { lumberControls(world, it) }
                controls.size shouldBe width * width
                controls.all { it.nativeTarget != null && it.action == LumberInput(LumberAction.CHOP_TREE) } shouldBe true
                for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) for (column in 0 until width) {
                    fun aimed(distance: Double, side: Double = column + .5): Boolean {
                        val x = root.x + if (dx == 0) side else width * .5 + dx * (width * .5 + distance)
                        val z = root.z + if (dz == 0) side else width * .5 + dz * (width * .5 + distance)
                        val at = Location(world, x, root.y + 2.0, z)
                        at.direction = Vector(-dx, 0, -dz)
                        player.teleport(at)
                        return trunkInReach(player, controls)
                    }
                    aimed(4.49) shouldBe true
                    aimed(4.51) shouldBe false
                    aimed(1.0, width + .05) shouldBe false
                    aimed(2.01) shouldBe true
                    trunkInReach(shortReach, controls) shouldBe false
                    aimed(1.99) shouldBe true
                    trunkInReach(shortReach, controls) shouldBe true
                }
            }
        }
    }

    test("shared workpiece styles preserve every rendered field for both glow inputs and content types") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("lumber_style")
            val presentation = PacketLumberPresentation(paper.createSimplePlugin("LumberStyle"),
                mockk<PaperPacketDisplays>(relaxed = true), world.name, "arcfarms.use",
                LumberPose(world.name, 188.5, 73.0, 182.2), 5.5) {}
            val render = PacketLumberPresentation::class.java.getDeclaredMethod(
                "rendered", World::class.java, LumberSceneGeometry.Part::class.java, LumberVisualView::class.java,
            ).apply { isAccessible = true }
            val baseStyle = SceneDisplayStyle(Display.Billboard.FIXED, Display.Brightness(12, 12),
                0, 2, 1.25f, 0f, 0f, 0f, 0f, false, null)
            val styles = mutableMapOf<Boolean, SceneDisplayStyle>()
            val tree = LumberTreeSnapshot(WorksitePosition(world.name, -17, 72, 31), emptyList(), emptyList())
            try {
                for (root in listOf(null, tree)) for (action in listOf(null, LumberInput(LumberAction.CHOP_TREE))) {
                    for (highlight in listOf(false, true)) for (visible in listOf(false, true)) {
                        for (model in listOf(null, "arc_farms:cedar_sawmill_raw")) {
                            val part = LumberSceneGeometry.Part("workpiece", Vector3f(-16.5f, 74f, 33f),
                                Vector3f(.5f, 2f, .75f), Quaternionf().rotationY(.7f),
                                block = "minecraft:oak_log[axis=y]", itemModel = model,
                                visible = visible, action = action, highlight = highlight)
                            val view = LumberVisualView(LumberState(tree = root), 0, emptySet(), 0, 0)
                            val actual = render.invoke(presentation, world, part, view) as ScenePart<*>
                            val glowing = action != null || highlight
                            actual.style shouldBe baseStyle.copy(glowing = glowing,
                                glowColor = if (glowing) Color.fromRGB(0xffc857) else null)
                            (actual.style === styles.getOrPut(glowing) { actual.style }) shouldBe true
                            val again = render.invoke(presentation, world, part, view) as ScenePart<*>
                            (again.style === actual.style) shouldBe true
                            actual.key shouldBe part.id
                            actual.visible shouldBe visible
                            val anchor = if (root == null) Location(world, 188.5, 73.0, 182.2)
                                else Location(world, -17.0, 72.0, 31.0)
                            val translation = Vector3f(part.center).sub(anchor.x.toFloat(), anchor.y.toFloat(), anchor.z.toFloat())
                            if (model == null) translation.add(part.rotation.transform(Vector3f(part.size).mul(-.5f)))
                            actual.pose.location() shouldBe anchor
                            actual.pose.transformation() shouldBe Transformation(translation, part.rotation, part.size, Quaternionf())
                            if (model == null) (actual as ScenePart.Block<*>).block() shouldBe Bukkit.createBlockData(part.block!!)
                            else {
                                (actual as ScenePart.Item<*>).item() shouldBe CedarSawmillDisplays.item(model)
                                actual.itemTransform shouldBe ItemDisplay.ItemDisplayTransform.NONE
                            }
                        }
                    }
                }
                styles.size shouldBe 2
            } finally { presentation.cleanup("test") }
        }
    }
})
