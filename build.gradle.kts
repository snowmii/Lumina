import net.fabricmc.loom.task.RenderDocRunTask
import net.fabricmc.loom.task.RenderDocRunUITask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("net.fabricmc.fabric-loom")
    id("org.jetbrains.kotlin.jvm")
}

repositories {
    mavenCentral()
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") { name = "Modrinth" } }
        filter { includeGroup("maven.modrinth") }
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${providers.gradleProperty("minecraft_version").get()}")
    implementation("net.fabricmc:fabric-loader:${providers.gradleProperty("loader_version").get()}")
    "localRuntime"("net.litetex.mcm:dev-auth-neo:${providers.gradleProperty("dev_auth_neo_version").get()}")
    implementation("me.snowmii:mc-dlss:2.0.0")
    implementation("net.fabricmc.fabric-api:fabric-api:${providers.gradleProperty("fabric_api_version").get()}")
    implementation("net.fabricmc:fabric-language-kotlin:${providers.gradleProperty("fabric_kotlin_version").get()}")
    testImplementation(kotlin("test"))
}

apply(from = "gradle/shaders.gradle.kts")
apply(from = "gradle/profiling.gradle.kts")
apply(from = "gradle/dev-mods.gradle.kts")

tasks.processResources {
    val modVersion = project.version.toString()
    inputs.property("version", modVersion)
    filesMatching("fabric.mod.json") {
        expand("version" to modVersion)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 25
}

tasks.named<JavaCompile>("compileJava") {
    dependsOn(tasks.named("compileKotlin"))
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

tasks.jar {
    val projectName = project.name
    inputs.property("projectName", projectName)
    from("LICENSE") {
        rename { "${it}_$projectName" }
    }
}

tasks.register<Test>("testLazyOnDemandBlasVulkan") {
    group = "verification"
    description = "Checks proxy feedback and triangle BLAS realization with Vulkan synchronization validation"
    dependsOn(tasks.testClasses)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter.includeTestsMatching("*LazyOnDemandBlasVulkanTest")
    environment("LUMINA_TEST_VULKAN", "1")
    val implicitLayers = layout.buildDirectory.dir("lazy-blas-empty-implicit-layers")
    doFirst { implicitLayers.get().asFile.mkdirs() }
    environment("VK_IMPLICIT_LAYER_PATH", implicitLayers.get().asFile.absolutePath)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.withType<Test>().configureEach {
    System.getenv("LUMINA_TEST_VULKAN")?.let { environment("LUMINA_TEST_VULKAN", it) }
}

loom {
    runs {
        create("profilePipeline") { client() }
        create("reference") { client() }
    }
}

// Loom re-fetches missing asset objects on every launch; skip when this MC version's index exists unless forced.
tasks.matching { it.name == "downloadAssets" }.configureEach {
    val forced = providers.gradleProperty("lumina.downloadAssets").orNull == "true"
    val mcVersion = providers.gradleProperty("minecraft_version").get()
    val indexes = gradle.gradleUserHomeDir.resolve("caches/fabric-loom/assets/indexes")
    onlyIf { forced || indexes.listFiles { f -> f.name.startsWith("$mcVersion-") }.isNullOrEmpty() }
}

val mcDlssBuild = gradle.includedBuild("mc-dlss")
val dlssDataDir = mcDlssBuild.projectDir.resolve("build/dlss-data")

fun JavaExec.forwardProperty(gradleProp: String, sysProp: String = gradleProp) {
    providers.gradleProperty(gradleProp).orNull?.let { systemProperty(sysProp, it) }
}

tasks.withType<JavaExec>()
    .matching { it.name.startsWith("runClient") || it.name == "runProfilePipeline" || it.name == "runReference" }
    .configureEach {
        workingDir = layout.projectDirectory.dir("run").asFile
        dependsOn(mcDlssBuild.task(":streamline:provisionStreamlineSdk"))

        val diagnosticRun = name == "runReference" || name == "runProfilePipeline"
        val heap = providers.gradleProperty("lumina.clientHeap").orNull ?: if (diagnosticRun) "3G" else "6G"
        jvmArgs(
            "--enable-native-access=ALL-UNNAMED",
            "-XX:+UseZGC",
            "-Xmx$heap",
            if (diagnosticRun) "-Xms512M" else "-Xms2G",
        )
        if (providers.gradleProperty("lumina.nmt").orNull == "true") {
            jvmArgs("-XX:NativeMemoryTracking=summary")
        }

        args("--graphicsBackend", "vulkan")
        systemProperty("oshi.os.windows.hkeyperfdata", "false")
        forwardProperty("MC_DEBUG_ENABLED")
        forwardProperty("MC_DEBUG_HOTKEYS")
        systemProperty("lumina.debug.deviceFault", providers.gradleProperty("lumina.debug.deviceFault").getOrElse("false"))
        systemProperty("lumina.debug.gpuMarkers",
            providers.gradleProperty("lumina.debug.gpuMarkers").getOrElse((name == "runClientRenderDoc").toString()))
        forwardProperty("lumina.memoryLog")
        systemProperty("mc.dlss.sdk-path", dlssDataDir.absolutePath)
        systemProperty("mc.dlss.data-path", dlssDataDir.absolutePath)

        forwardProperty("devauth.enabled")
        forwardProperty("devauth.account")
        forwardProperty("devauth.microsoft.oauth2.grant-flow")
        forwardProperty("profile.pipelineStats", "lumina.profile.pipelineStats")
        forwardProperty("lumina.memoryCapture")

        for (dlssProp in listOf(
            "enabled", "mode", "preset", "rr-preset",
            "output-width", "output-height", "debug-log",
            "legacy-present", "profile-present-alternate",
        )) {
            forwardProperty("mc.dlss.$dlssProp")
        }

        // Streamline/DLSS interferes with RenderDoc Vulkan capture unless explicitly enabled.
        if (name == "runClientRenderDoc" && providers.gradleProperty("mc.dlss.enabled").orNull == null) {
            systemProperty("mc.dlss.enabled", "false")
        }

        if (name == "runProfilePipeline") {
            providers.gradleProperty("profile.server").orNull?.trim('"', '\'')?.takeIf(String::isNotEmpty)?.let {
                args("--quickPlayMultiplayer", it)
            }
            providers.gradleProperty("profile.world").orNull?.trim('"', '\'')?.takeIf(String::isNotEmpty)?.let {
                args("--quickPlaySingleplayer", it)
            }
            val reportDirectory = providers.gradleProperty("profile.directory").orNull?.let { file(it) }
                ?: layout.buildDirectory.dir("reports/gpu").get().asFile
            systemProperty("lumina.profile.directory", reportDirectory.absolutePath)
            systemProperty("lumina.profile.delaySeconds", providers.gradleProperty("profile.delaySeconds").getOrElse("0"))
            systemProperty("lumina.profile.warmup", providers.gradleProperty("profile.warmup").getOrElse("0"))
            systemProperty("lumina.profile.frames", providers.gradleProperty("profile.frames").getOrElse("6000"))
            forwardProperty("profile.taker", "lumina.profile.taker")
            forwardProperty("profile.featureOwners", "lumina.profile.featureOwners")
            forwardProperty("profile.jfr", "lumina.profile.jfr")
        }

        if (name == "runReference") {
            val world = providers.gradleProperty("reference.world").orNull?.trim('"', '\'') ?: "ray-tracing-test-place"
            args("--quickPlaySingleplayer", world)
            systemProperty("lumina.reference.directory", layout.buildDirectory.dir("reports/reference").get().asFile.absolutePath)
            for (refProp in listOf(
                "frames", "measure", "warmup", "settleSeconds", "perf", "time", "views",
                "configs", "motion", "strafe", "strafeFrames", "freeze", "showWindow", "saveMovingRaw",
            )) {
                forwardProperty("reference.$refProp", "lumina.reference.$refProp")
            }
            if (providers.gradleProperty("profile.taker").orNull == "true") {
                systemProperty("lumina.profile.taker", "true")
                systemProperty("lumina.profile.directory", layout.buildDirectory.dir("reports/gpu").get().asFile.absolutePath)
                systemProperty("lumina.profile.frames", providers.gradleProperty("profile.frames").getOrElse("300"))
                forwardProperty("profile.warmup", "lumina.profile.warmup")
            }
        }
    }

val renderDocCmd = extra["renderDocCmd"] as RegularFile
val renderDocUi = extra["renderDocUi"] as RegularFile
val renderDocCaptureTemplate = extra["renderDocCaptureTemplate"] as RegularFile
@Suppress("UNCHECKED_CAST")
val invokeLoomWriteArgFile = extra["invokeLoomWriteArgFile"] as (Task) -> Unit

tasks.named<RenderDocRunTask>("runClientRenderDoc").configure {
    dependsOn("ensureRenderDoc")
    renderDocExecutable.set(renderDocCmd)
    renderDocArgs.addAll("--capture-file", renderDocCaptureTemplate.asFile.absolutePath, "--opt-hook-children")
    doFirst {
        renderDocCaptureTemplate.asFile.parentFile.mkdirs()
        // Loom's RenderDocRunTask.exec() passes @argFile without calling AbstractRunTask.writeArgFile().
        invokeLoomWriteArgFile(this)
    }
}

tasks.named<RenderDocRunUITask>("startRenderDocUI").configure {
    dependsOn("ensureRenderDoc")
    renderDocExecutable.set(renderDocUi)
}
