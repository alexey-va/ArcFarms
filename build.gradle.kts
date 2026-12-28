import java.security.MessageDigest

plugins {
    kotlin("jvm") version "2.3.0"
    id("com.gradleup.shadow") version "9.3.0"
    id("io.github.drownek.plugwright") version "2.0.4"
    jacoco
}
group = "ru.ruscrafting"
version = "0.47.48"
description = "Shared farm, lumbermill, and mine activities for RusCrafting"

val integrationTestSourceSet = sourceSets.create("integrationTest") {
    kotlin.srcDir("src/integrationTest/kotlin")
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
}

repositories {
    mavenCentral()
    maven("https://repo.rus-crafting.ru/grocermc/") {
        content {
            includeGroup("ru.ruscrafting.arc")
            includeModule("ru.ruscrafting.thirdparty", "placeholderapi")
        }
    }
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://maven.enginehub.org/repo/")
    maven("https://repo.codemc.io/repository/maven-public/")
    maven("https://jitpack.io")
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
kotlin { jvmToolchain(25) }

val arcCoreVersion = "2.7.114"

dependencies {
    implementation(kotlin("stdlib"))
    implementation("ru.ruscrafting.arc:arc-core:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-paper:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-menu:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-paper-menu:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-redis:$arcCoreVersion")
    compileOnly("ru.ruscrafting.arc:arc-core-paper-api:$arcCoreVersion")
    compileOnly("ru.ruscrafting.arc:arc-dungeons-api:0.1.6")
    compileOnly("ru.ruscrafting.arc:arc-onboarding-api:0.1.1")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable-jvm:0.4.0")

    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.16")
    compileOnly("com.sk89q.worldedit:worldedit-bukkit:7.3.18")
    compileOnly("ru.ruscrafting.thirdparty:placeholderapi:2.12.3")
    compileOnly("net.luckperms:api:5.5")
    compileOnly("dev.aurelium:auraskills-api-bukkit:2.3.12")
    compileOnly("com.github.retrooper:packetevents-spigot:2.12.1") {
        exclude(group = "io.netty")
    }
    compileOnly("com.github.MilkBowl:VaultAPI:1.7") {
        exclude(group = "org.bukkit", module = "bukkit")
    }

    testImplementation("io.kotest:kotest-runner-junit5:6.0.7")
    testImplementation("io.kotest:kotest-assertions-core:6.0.7")
    testImplementation("io.mockk:mockk:1.14.7")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-testing:$arcCoreVersion")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-api:$arcCoreVersion")
    testImplementation("com.sk89q.worldguard:worldguard-bukkit:7.0.22")
    testImplementation("ru.ruscrafting.arc:arc-dungeons-api:0.1.6")
    testImplementation("ru.ruscrafting.arc:arc-onboarding-api:0.1.1")
    testRuntimeOnly("ru.ruscrafting.thirdparty:placeholderapi:2.12.3")
    testRuntimeOnly("com.github.retrooper:packetevents-spigot:2.15.1") {
        exclude(group = "io.netty")
    }
    testImplementation("net.luckperms:api:5.5")
    testImplementation("dev.aurelium:auraskills-api-bukkit:2.3.12")
    testImplementation("com.github.MilkBowl:VaultAPI:1.7") {
        exclude(group = "org.bukkit", module = "bukkit")
    }
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    "integrationTestImplementation"(sourceSets.test.get().output)
    "integrationTestImplementation"("ru.ruscrafting.arc:arc-core-integration-testing:$arcCoreVersion")
    configurations["integrationTestImplementation"].extendsFrom(configurations["testImplementation"])
    configurations["integrationTestRuntimeOnly"].extendsFrom(configurations["testRuntimeOnly"])
}

tasks {
    register<JavaExec>("validateCedarSawmill") {
        group = "verification"
        description = "Validates stable native sawmill parts and exports the packaged runtime poses."
        dependsOn("classes")
        classpath = sourceSets.main.get().runtimeClasspath + sourceSets.main.get().compileClasspath
        mainClass.set("ru.ruscrafting.farms.paper.lumber.sawmill.CedarSawmillExport")
        args(layout.buildDirectory.file("reports/sawmill-preview/runtime-export.json").get().asFile.absolutePath)
    }
    register<JavaExec>("validateMineDisplayModels") {
        group = "verification"
        description = "Rejects coplanar display faces in authored mine models and sampled animation poses."
        dependsOn("classes")
        classpath = sourceSets.main.get().runtimeClasspath + sourceSets.main.get().compileClasspath
        mainClass.set("ru.ruscrafting.farms.paper.mine.expedition.MineDisplayModelValidation")
    }
    withType<Test>().configureEach {
        // MockK/ByteBuddy must attach inside the forked JVM on JDK 25. Without this,
        // the external helper can hang and leave an orphan Gradle Test Executor.
        jvmArgs("-Djdk.attach.allowAttachSelf=true")
    }
    processResources {
        inputs.property("pluginVersion", project.version)
        filesMatching("plugin.yml") { expand("version" to project.version) }
    }
    test {
        useJUnitPlatform()
        // The full MockBukkit suite constructs several complete 64x64 worlds.
        // Keep the heap above the JVM default and recycle the worker before
        // retained server fixtures accumulate across the whole 200+ class suite.
        maxHeapSize = "1536m"
        // An exhausted worker cannot continue reliably; fail instead of hanging
        // until the CI timeout while unrelated tests cascade with OOM errors.
        jvmArgs("-XX:+ExitOnOutOfMemoryError")
        // The mine fixtures alone can exhaust a 1536 MiB worker in a batch of 64 classes.
        forkEvery = 32
        // MockBukkit owns a process-global server. Run independent JVMs, never concurrent worlds in one JVM.
        maxParallelForks = 2
        systemProperty("arcfarms.projectDir", projectDir.absolutePath)
        providers.gradleProperty("ruscraftingOpsRoot")
            .orElse(providers.environmentVariable("RUSCRAFTING_OPS_ROOT"))
            .orNull
            ?.let { systemProperty("ruscrafting.opsRoot", it) }
    }
    register<Test>("integrationTest") {
        description = "Runs the disposable cross-node Redis integration tests."
        group = "verification"
        testClassesDirs = integrationTestSourceSet.output.classesDirs
        classpath = integrationTestSourceSet.runtimeClasspath
        useJUnitPlatform()
        shouldRunAfter(test)
    }
    jar { archiveClassifier.set("plain") }
    shadowJar {
        dependsOn("validateMineDisplayModels", "validateCedarSawmill")
        archiveClassifier.set("")
        mergeServiceFiles()
        exclude("org/slf4j/**")
        exclude("com/sk89q/**")
        exclude("org/bukkit/**")
        exclude("io/papermc/**")
        // ARC is the sole native sidebar host; consumers share only its API class identity.
        exclude("ru/arc/paper/sidebar/**")
        exclude("ru/arc/paper/packet/PaperVisualPacketRuntime*.class")
        exclude("ru/arc/paper/display/PaperDisplayPassengerServiceProvider*.class")
        exclude("ru/arc/paper/scene/PaperSceneObservationServiceProvider*.class")
        exclude("ru/arc/paper/scene/PaperSceneEntityInfoServiceProvider*.class")
        exclude("ru/arc/paper/api/**")
        exclude("ru/arc/paper/sql/PaperSqlServiceProvider*.class")
        exclude("ru/arc/paper/sql/SharedPaperSqlService*.class")
        exclude("ru/arc/paper/redis/PaperRedisServiceProvider*.class")
        exclude("ru/arc/paper/redis/SharedPaperRedisService*.class")
        exclude("ru/arc/paper/metrics/PaperArcMetricsProvider*.class")
        exclude("ru/arc/paper/runtime/PaperNativeCleanupServiceProvider*.class")
        exclude("ru/arc/paper/inspection/**")
    }
    check { dependsOn(shadowJar, "integrationTest") }
}

// Real Paper tests need the shared ARC plugin, not only its compile-time API.
// CI supplies a matching ARC shadow jar; local unit/integration tasks remain
// independent of an ARC checkout.
val e2eArcJar = providers.gradleProperty("e2eArcJar").map { file(it) }
    .orElse(rootProject.file("build/paper-e2e/ARC.jar"))
val e2eArcCoreJar = providers.gradleProperty("e2eArcCoreJar").map { file(it) }
    .orElse(rootProject.file("build/paper-e2e/ArcCore.jar"))
val e2eCitizensJar = layout.buildDirectory.file("paper-e2e/Citizens-2.0.45-b4287.jar")
val e2eCitizensSha256 = "35cbb4c4e987c149f7db4b38ef56452cf3887081d0475f275ac217e79555c3ce"

fun File.sha256(): String =
    MessageDigest.getInstance("SHA-256").digest(readBytes()).joinToString("") { "%02x".format(it) }

// The pinned ARC full profile links its item lore listener to Citizens.
val prepareE2eCitizens = tasks.register<Exec>("prepareE2eCitizens") {
    val source = "https://ci.citizensnpcs.co/job/Citizens2/4287/artifact/dist/target/Citizens-2.0.45-b4287.jar"
    val jar = e2eCitizensJar.get().asFile
    inputs.property("source", source)
    outputs.file(e2eCitizensJar)
    onlyIf { !jar.isFile || jar.sha256() != e2eCitizensSha256 }
    commandLine(
        "curl", "-fsSL", "--retry", "3", "--connect-timeout", "15", "--max-time", "120",
        "--create-dirs", "--remove-on-error", "--output", jar.absolutePath, source,
    )
}
val verifyE2eProvider = tasks.register("verifyE2eProvider") {
    description = "Verifies the pinned providers used by the isolated Paper fixture."
    dependsOn(prepareE2eCitizens)
    inputs.files(e2eArcCoreJar, e2eCitizensJar)
    doLast {
        val checksums = listOf(
            e2eArcCoreJar.get() to "d1498779d74425d7569772d890e737e5f1139813effca7ad1693aba7d3984657",
            e2eCitizensJar.get().asFile to e2eCitizensSha256,
        )
        for ((provider, expected) in checksums) {
            val digest = provider.sha256()
            require(digest == expected) { "${provider.name} fixture checksum mismatch: $digest" }
        }
    }
}
tasks.withType<me.drownek.plugwright.AbstractPlugwrightTask>().configureEach {
    dependsOn(verifyE2eProvider)
}


// Real Paper coverage, with a one-bed order and a short mounted delivery route.
plugwright {
    minecraftVersion.set("26.3")
    runDir.set(layout.buildDirectory.dir("plugwright"))
    testsDir.set(layout.buildDirectory.dir("paper-client/e2e"))
    downloadNode.set(true)
    nodeVersion.set("22.14.0")
    acceptEula.set(true)
    downloadPlugins {
        url("https://github.com/MilkBowl/Vault/releases/download/1.7.3/Vault.jar")
    }
    jvmArgs.set(listOf("-Xms512M", "-Xmx2G", "-XX:ActiveProcessorCount=2"))
    writeFiles {
        file("plugins/PacketEvents.jar", rootProject.file("build/paper-e2e/PacketEvents.jar"))
        file("plugins/ARC.jar", e2eArcJar.get())
        file("plugins/ArcCore.jar", e2eArcCoreJar.get())
        file("plugins/Citizens.jar", e2eCitizensJar.get().asFile)
        file("server.properties", projectDir.resolve("src/test/e2e/fixtures/server.properties"))
        file("plugins/ARC/modules/runtime.yml", projectDir.resolve("src/test/e2e/fixtures/arc-runtime.yml"))
        file("plugins/ARC/modules/redis.yml", projectDir.resolve("src/test/e2e/fixtures/arc-redis.yml"))
        file("plugins/ArcFarms/data/farm-routes.json", projectDir.resolve("src/test/e2e/fixtures/farm-routes.json"))
        file("plugins/ArcFarms/data/farm-locations.json", projectDir.resolve("src/test/e2e/fixtures/farm-locations.json"))
        file(
            "plugins/ArcFarms/config.yml",
            projectDir.resolve("src/main/resources/config.yml").readText()
                .replace("network:\n  enabled: true", "network:\n  enabled: false")
                .replace("menu-presentation: DIALOG", "menu-presentation: INVENTORY")
                .replace("default: ru", "default: en")
                .replace("use-client-locale: true", "use-client-locale: false")
                .replace("particles: true", "particles: false")
                .replace("debug:\n  enabled: false", "debug:\n  enabled: true")
                .replace("world: sp11", "world: world")
                .replace("lumber: {server: spawn, world: rc_atelier_cedar_sawmill,", "lumber: {server: spawn, world: world,")
                .replace("preparation-patch-size: 100", "preparation-patch-size: 1")
                .replace("preparation-patch-max-size: 256", "preparation-patch-max-size: 1")
                .replace("field-completion-percent: 90", "field-completion-percent: 100")
                .replace("seeder-every-shifts: 2", "seeder-every-shifts: 0")
                .replace("rare-order-chance-percent: 20", "rare-order-chance-percent: 0")
                .replace(Regex("care-types: \\[[^\\n]+\\]"), "care-types: [WEEDS]")
                .replace("care-targets-per-player: 15", "care-targets-per-player: 1")
                .replace("care-targets-max: 45", "care-targets-max: 1")
                .replace(Regex("crops: \\[[^\\n]*:[^\\n]*\\]"), "crops: [WHEAT:1]")
                .replace("crates: 3", "crates: 1")
                .replace("x: 212.5, y: 49.0, z: 463.5", "x: 108.5, y: -60.0, z: 0.5")
                .replace(Regex("x: 212\\.5, y: 49\\.0, z: [0-9.]+"), "x: 112.5, y: -60.0, z: 10.5")
                .replace("x: 201.65\n      y: 49.0\n      z: 453.46", "x: 116.5\n      y: -60.0\n      z: 0.5")
                .replace("checkpoint-radius: 8.0", "checkpoint-radius: 2.0")
                .replace(
                    Regex("(?ms)^mine-zones:.*?(?=^[a-z][a-z-]*:|\\z)"),
                    "mine-zones: {}\n",
                )
                .replace(
                    "bounds: {min: [109, -64, 363], max: [298, 139, 575]}",
                    "bounds: {min: [96, -64, -16], max: [128, -40, 16]}",
                )
                .also { check("bounds: {min: [96, -64, -16], max: [128, -40, 16]}" in it) {
                    "Paper fixture must use the one-bed farm around its test delivery point"
                } }
                .replace(Regex("region: [^\\n]+"), "bounds:\n      min: [-8, 20, -8]\n      max: [8, 80, 8]")
        )
    }
}

tasks.named<me.drownek.plugwright.PlugwrightTestTask>("plugwrightTest") {
    serverJarPath.set(rootProject.file("build/paper-e2e/paper.jar").absolutePath)
}
