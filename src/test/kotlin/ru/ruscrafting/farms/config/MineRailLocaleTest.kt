package ru.ruscrafting.farms.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.config.Config
import java.nio.file.Files
import java.nio.file.Path

class MineRailLocaleTest:FunSpec({
    test("rail guidance and equipment are complete and match tracked profiles when configured") {
        val temp=Files.createTempDirectory("mine-rail-locale")
        Files.createDirectories(temp.resolve("lang"))
        val keys=listOf("rail-controls","rail-complete","rail-jammed","rail-empty",
            "rail-service-jam-target","rail-service-cassette-target","rail-service-feeder-target","rail-cassette-carried","rail-service-done",
            "stage.rail_goal","item.rail_cassette")
        val ops=System.getProperty("ruscrafting.opsRoot")?.let(Path::of)
        for(lang in listOf("ru","en")) {
            requireNotNull(javaClass.classLoader.getResourceAsStream("lang/$lang.yml")).use {
                Files.copy(it,temp.resolve("lang/$lang.yml"))
            }
            val bundled=Config(temp,"lang/$lang.yml")
            for(key in keys) {
                val expected=bundled.string("mine.working.$key")
                expected.isNotBlank() shouldBe true
                if (ops != null) {
                    for(profile in listOf("classic","classic_survival","parkour"))
                        ops.resolve("$profile/plugins/ArcFarms").readProfileConfig("lang/$lang.yml")
                            .string("mine.working.$key") shouldBe expected
                }
            }
        }
    }
})
