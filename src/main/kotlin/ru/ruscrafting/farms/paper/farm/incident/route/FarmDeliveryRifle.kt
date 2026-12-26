package ru.ruscrafting.farms.paper.farm.incident.route

import kotlin.math.roundToInt

/** One virtual clip per participant, never a stack of convertible world ammunition. */
internal class FarmDeliveryRifle {
    var loaded = CAPACITY
        private set
    var model = HIP
        private set
    private var lastShot: Long? = null
    private var sampledAge = 0

    val animating: Boolean get() = lastShot != null && sampledAge < if (loaded == 0) RELOAD_TICKS else SHOT_TICKS

    fun shoot(tick: Long, cooldown: Int): Boolean {
        lastShot?.let { previous ->
            val age = tick - previous
            if (age < cooldown || loaded == 0 && age < RELOAD_TICKS) return false
            if (loaded == 0) loaded = CAPACITY
        }
        loaded--
        lastShot = tick
        sampledAge = -1
        return true
    }

    /** The visual clock may skip a tick. The reload deadline and next shot never depend on frame delivery. */
    fun sample(tick: Long): Frame? {
        val shot = lastShot ?: return null
        val age = (tick - shot).coerceIn(0, RELOAD_TICKS.toLong()).toInt()
        if (!animating || age <= sampledAge) return null
        val previous = sampledAge
        sampledAge = age
        val reloaded = loaded == 0 && age >= RELOAD_TICKS
        if (reloaded) loaded = CAPACITY
        val reload = loaded == 0 && age >= SHOT_TICKS
        model = when {
            age < SHOT_TICKS -> fireModels[age]
            reload -> reloadModels[age - SHOT_TICKS]
            else -> HIP
        }
        val step = if (reload) (age - SHOT_TICKS) * CAPACITY / (RELOAD_TICKS - SHOT_TICKS) else null
        val changed = step != null && (previous < SHOT_TICKS ||
            step != (previous - SHOT_TICKS) * CAPACITY / (RELOAD_TICKS - SHOT_TICKS))
        return Frame(model, age == 0 || reloaded, step.takeIf { changed },
            if (reload) accents.lastOrNull { it > previous && it <= age } else null)
    }

    data class Frame(val model: String, val showCount: Boolean, val reloadStep: Int?, val accent: Int?)

    companion object {
        const val CAPACITY = 8
        const val RELOAD_TICKS = 46
        private const val SHOT_TICKS = 3
        private const val BASE = "arc:event_sights/m1_garand_"
        const val HIP = BASE + "hip"
        private val fireModels = List(SHOT_TICKS) { BASE + "fire_hip_${it + 1}" }
        // ArcEvents' FirearmReloadAnimation uses the hip alias at both ends of a 40-frame reload.
        // Leave the large initial and final hand movements on consecutive ticks.
        private val reloadModels = List(RELOAD_TICKS - SHOT_TICKS) { tick ->
            val last = RELOAD_TICKS - SHOT_TICKS - 1
            val frame = when {
                tick <= 6 -> tick
                tick >= last - 6 -> 39 - (last - tick)
                else -> 6 + ((tick - 6) * 27.0 / (last - 12)).roundToInt()
            }
            if (frame == 0 || frame == 39) HIP else BASE + "reload_" + frame.toString().padStart(2, '0')
        }
        // The eject, clip insertion and bolt close match Garand reload frames 09, 23 and 30.
        val accents = listOf(9, 23, 30).map { frame ->
            SHOT_TICKS + reloadModels.indexOf(BASE + "reload_" + frame.toString().padStart(2, '0'))
        }
    }
}
