package ru.ruscrafting.farms.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path

class FarmLeaderboardConfigTest : FunSpec({
    test("a farm board is opt-in and its position survives config synchronization") {
        val root = Files.createTempDirectory("arcfarms-leaderboard-config")
        writeConfig(root)
        ArcFarmsConfig.load(root).farms.single().leaderboard shouldBe null

        writeConfig(root, "{x: 198.7, y: 49, z: 457.57}")
        val expected = FarmLeaderboardSettings(198.7, 49.0, 457.57)
        ArcFarmsConfig.synchronize(root).farms.single().leaderboard shouldBe expected
        ArcFarmsConfig.inspect(root).farms.single().leaderboard shouldBe expected

        writeConfig(root)
        ArcFarmsConfig.synchronize(root).farms.single().leaderboard shouldBe null
    }

    test("an explicit farm board requires three finite coordinates") {
        val root = Files.createTempDirectory("arcfarms-invalid-leaderboard-config")
        val invalidPositions = mapOf(
            "{}" to "x",
            "null" to "x",
            "{y: 49, z: 458}" to "x",
            "{x: 199, z: 458}" to "y",
            "{x: 199, y: 49}" to "z",
            "{x: 'NaN', y: 49, z: 458}" to "x",
            "{x: 199, y: 'Infinity', z: 458}" to "y",
            "{x: 199, y: 49, z: north}" to "z",
        )
        invalidPositions.forEach { (position, axis) ->
            writeConfig(root, position)
            shouldThrow<IllegalArgumentException> { ArcFarmsConfig.inspect(root) }
                .message shouldContain "farm-zones.communal_farm.leaderboard.$axis must be a finite number"
        }
    }

    test("a farm board must be in the configured cuboid, including the last block") {
        val root = Files.createTempDirectory("arcfarms-leaderboard-bounds")
        writeConfig(root, "{x: 298.99, y: 49, z: 575.99}")
        ArcFarmsConfig.inspect(root).farms.single().leaderboard shouldBe FarmLeaderboardSettings(298.99, 49.0, 575.99)

        for (position in listOf("{x: 299, y: 49, z: 575}", "{x: 298, y: -64.01, z: 575}")) {
            writeConfig(root, position)
            shouldThrow<IllegalArgumentException> { ArcFarmsConfig.inspect(root) }
                .message shouldContain "farm-zones.communal_farm.leaderboard is outside the farm zone bounds"
        }
    }
})

private fun writeConfig(root: Path, boardYaml: String? = null) {
    val source = requireNotNull(FarmLeaderboardConfigTest::class.java.getResourceAsStream("/config.yml"))
        .bufferedReader().use { it.readText() }
    val zoneHeader = "farm-zones:\n  communal_farm:\n"
    check(zoneHeader in source) { "Missing bundled farm zone fixture" }
    val config = if (boardYaml == null) source else {
        source.replaceFirst(zoneHeader, "$zoneHeader    leaderboard: $boardYaml\n")
    }
    Files.writeString(root.resolve("config.yml"), config)
}
