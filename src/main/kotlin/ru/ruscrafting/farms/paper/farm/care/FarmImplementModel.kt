package ru.ruscrafting.farms.paper.farm.care

import org.bukkit.Material
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.farms.domain.FarmSeederStage
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class FarmImplementPart(val material: Material, val transform: Transformation, val axleX: Float? = null) {
    /** Spin the face and its off-centre copper crank about the axle, never the block's corner. */
    fun rolling(angle: Float, lead: Double): Transformation {
        val axle = Vector3f(0f, FarmImplementModel.WHEEL_RADIUS, -lead.toFloat())
        val rotation = Quaternionf().rotateX(angle)
        val corner = rotation.transform(Vector3f(transform.translation).sub(axle)).add(axle)
        return Transformation(corner, rotation.mul(transform.leftRotation), transform.scale, Quaternionf())
    }
}

/** Signed travel in the horse frame. A turn advances the outer wheel and reverses the inner one. */
internal class FarmWheelTravel {
    private var advance = 0.0
    private var turn = 0.0

    fun move(dx: Double, dz: Double, before: Float, after: Float) {
        val yaw = Math.toRadians(Math.IEEEremainder((after - before).toDouble(), 360.0))
        val mid = Math.toRadians(before.toDouble()) + yaw / 2
        advance += dz * cos(mid) - dx * sin(mid)
        turn += yaw
    }

    fun angle(x: Float) = Math.IEEEremainder((advance + x * turn) / FarmImplementModel.WHEEL_RADIUS, 2 * Math.PI).toFloat()
}

/** Local to the horse's hooves. +Z is forward, so both implements trail the same passenger bench. */
internal object FarmImplementModel {
    const val SEAT_HEIGHT = 1.0
    const val WHEEL_RADIUS = .5f

    /** Forward projection of the swept lanes, not a second contact area. Preserve gaps and disabled sections. */
    fun swath(stage: FarmSeederStage, spacing: Double, count: Int, radius: Double, active: Int): List<FarmImplementPart> =
        buildList {
            val halfSpan = (count - 1) * spacing / 2
            // Keep the end tabs in view even from the driver's narrower first-person camera.
            val front = (halfSpan + radius + 1.5).toFloat().coerceAtLeast(4.5f)
            val tint = if (stage == FarmSeederStage.TILLING) Material.YELLOW_STAINED_GLASS else Material.LIME_STAINED_GLASS
            fun strip(left: Float, width: Float, z: Float, depth: Float) {
                val origin = Vector3f(left, .16f, z)
                add(FarmImplementPart(tint, Transformation(origin, Quaternionf(), Vector3f(width, .08f, depth), Quaternionf())))
            }
            var start: Double? = null
            var end = 0.0
            fun finish() {
                val left = start?.toFloat() ?: return
                strip(left, end.toFloat() - left, front, .38f)
                strip(left, .18f, front - 1.05f, 1.05f)
                strip(end.toFloat() - .18f, .18f, front - 1.05f, 1.05f)
            }
            for (index in count - 1 downTo 0) {
                if (active and (1 shl index) == 0) continue
                val center = halfSpan - index * spacing
                if (start == null || center - radius > end) {
                    finish()
                    start = center - radius
                }
                end = center + radius
            }
            finish()
        }

    fun parts(
        stage: FarmSeederStage,
        leadDistance: Double,
        spacing: Double,
        seatCount: Int,
    ): List<FarmImplementPart> = buildList {
        val bench = -leadDistance.toFloat()
        val width = ((seatCount - 1) * spacing + .94).toFloat().coerceAtLeast(1.9f)
        val seatWidth = if (seatCount == 1) .95f else (spacing.toFloat() - .04f).coerceAtMost(.95f)
        val rows = (width / .9f).roundToInt().coerceIn(2, 5)
        val bar = bench - .88f

        fun box(
            material: Material, x: Float, y: Float, z: Float,
            w: Float, h: Float, d: Float, pitch: Float = 0f, yaw: Float = 0f, rolling: Boolean = false,
        ) {
            val rotation = Quaternionf().rotateY(yaw).rotateX(pitch)
            val size = Vector3f(w, h, d)
            // BlockDisplay rotates around its corner, while the assembly is dimensioned by centres.
            val corner = rotation.transform(Vector3f(size).mul(-.5f)).add(x, y, z)
            add(FarmImplementPart(material, Transformation(corner, rotation, size, Quaternionf()), x.takeIf { rolling }))
        }

        // Two rising shafts, a bench on a through axle and two stepped iron tyres.
        box(Material.POLISHED_ANDESITE, 0f, .50f, bench, width + .57f, .22f, .22f)
        box(Material.MANGROVE_PLANKS, 0f, .728f, bench, width + .08f, .24f, .34f)
        repeat(seatCount) { i ->
            val x = ((seatCount - 1) / 2f - i) * spacing.toFloat()
            box(Material.OAK_PLANKS, x, SEAT_HEIGHT.toFloat() - .08f, bench, seatWidth, .16f, .54f)
        }
        for (side in listOf(-1f, 1f)) {
            val wheel = side * (width / 2f + .17f)
            val shaft = side * .45f
            box(
                Material.SPRUCE_PLANKS, shaft, .83f, bench / 2f,
                .13f, .14f, hypot(bench, .32f), atan2(-.32f, -bench),
            )
            box(Material.COPPER_BLOCK, shaft, .99f, 0f, .32f, .23f, .21f)
            box(Material.POLISHED_BLACKSTONE, wheel, .5f, bench, .20f, 1f, .64f)
            box(Material.POLISHED_BLACKSTONE, wheel, .5f, bench, .21f, .64f, 1f)
            // The stepped tyre keeps its contact patch. The turning wood and copper make a full turn readable.
            box(Material.SPRUCE_PLANKS, wheel, .5f, bench, .25f, .59f, .59f, .7854f, rolling = true)
            box(Material.COPPER_BLOCK, wheel, .62f, bench, .35f, .45f, .17f, rolling = true)
            box(Material.DARK_OAK_PLANKS, side * width * .31f, .64f, bench - .49f, .16f, .17f, .94f)
        }

        when (stage) {
            FarmSeederStage.TILLING -> {
                // A red toolbar and swept silver shares. Each leading edge meets the soil.
                box(Material.RED_CONCRETE, 0f, .665f, bar, width + .18f, .23f, .3f)
                for (side in listOf(-1f, 1f)) {
                    box(Material.CUT_COPPER, side * width * .31f, .665f, bar, .19f, .285f, .34f)
                }
                repeat(rows) { i ->
                    val x = width * ((i + .5f) / rows - .5f)
                    box(Material.POLISHED_DEEPSLATE, x, .44f, bar - .15f, .15f, .53f, .17f, .49f)
                    box(Material.IRON_BLOCK, x, .181f, bar - .29f, .66f, .14f, .58f, .41f, .48f)
                }
            }
            FarmSeederStage.PLANTING -> {
                // An open teal grain hopper feeds a row of narrow coulters.
                box(Material.CUT_COPPER, 0f, .59f, bar, width + .06f, .13f, .50f)
                box(Material.WARPED_PLANKS, 0f, .91f, bar, width, .54f, .58f)
                box(Material.CUT_COPPER, 0f, 1.19f, bar, width + .1f, .1f, .70f)
                box(Material.RAW_GOLD_BLOCK, 0f, 1.25f, bar, width - .16f, .10f, .49f)
                for (side in listOf(-1f, 1f)) {
                    box(Material.COPPER_BLOCK, side * width * .26f, .957f, bar, .115f, .71f, .735f)
                }
                repeat(rows) { i ->
                    val x = width * ((i + .5f) / rows - .5f)
                    box(Material.POLISHED_ANDESITE, x, .34f, bar - .08f, .15f, .54f, .17f, .32f)
                    box(Material.POLISHED_DEEPSLATE, x, .09f, bar - .16f, .21f, .18f, .45f)
                }
            }
        }
    }
}
