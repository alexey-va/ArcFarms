package ru.ruscrafting.farms.paper.farm.leaderboard

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.TextDisplay.TextAlignment
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.scene.ScenePose
import ru.arc.paper.scene.SceneTextStyle
import ru.ruscrafting.farms.config.ArcFarmsLocale
import ru.ruscrafting.farms.config.MessageKey
import kotlin.math.PI

internal data class FarmBoardPage(val weekly: Boolean, val rows: List<FarmBoardEntry>)
internal data class FarmBoardEntry(val name: String, val score: Long)

/** Each text column is one multiline display. Coordinates below are measured from the reader's left. */
internal class FarmBoardLettering(private val locale: ArcFarmsLocale) {
    fun render(anchor: Location, page: FarmBoardPage): List<ScenePart.Text<String>> = buildList {
        fun label(
            id: String, text: Component, x: Float, y: Float, sx: Float, sy: Float,
            align: TextAlignment = TextAlignment.CENTER,
        ) {
            val textStyle = SceneTextStyle(lineWidth = 320, background = Color.fromARGB(0), shadowed = true, alignment = align)
            for (side in listOf(-1, 1)) {
                val turn = if (side == -1) Quaternionf().rotationY(PI.toFloat()) else Quaternionf()
                val pose = ScenePose(anchor, Transformation(
                    Vector3f(side * x, y, side * .156f), turn, Vector3f(sx, sy, 1f), Quaternionf(),
                ))
                add(ScenePart.Text("$id-$side", pose, FarmBoard.LIT, text, textStyle))
            }
        }

        label("title", locale.render(MessageKey.FARM_BOARD_TITLE), 0f, 3.555f, 1.36f, 1.36f)
        val period = if (page.weekly) MessageKey.FARM_BOARD_WEEK else MessageKey.FARM_BOARD_ALL
        label("period", locale.render(period), 0f, 3.323f, .97f, .95f)
        if (page.rows.isEmpty()) {
            label("empty", locale.render(MessageKey.FARM_BOARD_EMPTY), 0f, 2.195f, .95f, 1.06f)
            return@buildList
        }

        val rows = page.rows
        val ranks = Component.join(JoinConfiguration.newlines(), rows.indices.map {
            Component.text(it + 1, TextColor.color(MEDALS.getOrElse(it) { 0xcbb99e }))
        })
        val names = Component.join(JoinConfiguration.newlines(), rows.map { Component.text(it.name, TextColor.color(0xfff1d6)) })
        val scores = Component.join(JoinConfiguration.newlines(), rows.map {
            Component.text(it.score.toString().reversed().chunked(3).joinToString(" ").reversed(), TextColor.color(0xffd469))
        })
        // A 10px line pitch gives five evenly spaced rows. Keep short leaderboards centred.
        val height = if (rows.size < 4) 1.58f else 1.32f
        val bottom = 2.34f - rows.size * height * .125f
        val namePx = DialogTextLayout.naturalWidth(names) ?: 96
        val scorePx = DialogTextLayout.naturalWidth(scores) ?: 40
        val nameScale = minOf(1.13f, 2.40f / (namePx * PIXEL))
        val scoreScale = minOf(1.11f, 1.075f / (scorePx * PIXEL))
        // Native TextDisplay adds one pixel after centring each column on its longest line.
        label("rank", ranks, -1.90f, bottom, 1.13f, height)
        label("name", names, -1.554f + (namePx / 2f - 1f) * PIXEL * nameScale, bottom, nameScale, height, TextAlignment.LEFT)
        label("score", scores, 2.015f - (scorePx / 2f + 1f) * PIXEL * scoreScale, bottom, scoreScale, height, TextAlignment.RIGHT)
    }

    private companion object {
        const val PIXEL = .025f
        val MEDALS = listOf(0xffce52, 0xd4e8fb, 0xe9a16f)
    }
}
