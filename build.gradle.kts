import net.fabricmc.loom.task.RenderDocRunTask
import net.fabricmc.loom.task.RenderDocRunUITask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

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

	val sodiumCompatibilityVersion = providers.gradleProperty("sodium_version").orNull
		?.takeIf(String::isNotBlank) ?: "mc26.3-0.9.2-fabric"
	compileOnly("maven.modrinth:sodium:$sodiumCompatibilityVersion") { isTransitive = false }
	testImplementation("maven.modrinth:sodium:$sodiumCompatibilityVersion") { isTransitive = false }
	providers.gradleProperty("sodium_version").orNull?.takeIf(String::isNotBlank)?.let {
		"localRuntime"("maven.modrinth:sodium:$it") { isTransitive = false }
	}
	providers.gradleProperty("replaymod_version").orNull?.takeIf(String::isNotBlank)?.let {
		"localRuntime"("maven.modrinth:replaymod:$it") { isTransitive = false }
	}
}

fun resolveGlslc(): File {
	val env = System.getenv("VULKAN_SDK")
	val candidates = listOfNotNull(
		env?.let { file("$it/Bin/glslc.exe") },
		env?.let { file("$it/bin/glslc.exe") },
		env?.let { file("$it/bin/glslc") },
		file("/mnt/c/VulkanSDK/1.4.357.0/Bin/glslc.exe"),
		file("C:\\VulkanSDK\\1.4.357.0\\Bin\\glslc.exe"),
		file("C:\\VulkanSDK\\1.4.357.0\\bin\\glslc.exe"),
	)
	return candidates.firstOrNull { it.exists() } ?: file("glslc")
}


val compileHwTakerShader = tasks.register<Exec>("compileHwTakerShader") {
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/taker_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/taker_gi_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/skylight.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
	)
	inputs.files(fileTree("$shaderDir/include") { include("*.glsl") })
	outputs.file(output)
	// Perf experiments: -Ptaker.defines=A,B adds -DA -DB.
	val defines = providers.gradleProperty("taker.defines").orNull.orEmpty().split(',').filter { it.isNotBlank() }
	inputs.property("takerDefines", defines.joinToString(","))
	commandLine(listOf(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", "-I", shaderDir)
		+ defines.map { "-D$it" } + listOf(input, "-o", output))
}


val compileNeeAtPrepareShader = tasks.register<Exec>("compileNeeAtPrepareShader") {
    val shaderDir = file("src/main/resources/assets/lumina/shaders")
    val input = file("src/main/resources/assets/lumina/shaders/nee_at_prepare.comp")
    val output = file("src/main/resources/assets/lumina/shaders/nee_at_prepare.spv")
    inputs.files(input, fileTree("$shaderDir/include") { include("*.glsl") })
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileNeeAtEnvironmentShader = tasks.register<Exec>("compileNeeAtEnvironmentShader") {
    val shaderDir = file("src/main/resources/assets/lumina/shaders")
    val input = file("$shaderDir/nee_at_environment.comp")
    val output = file("$shaderDir/nee_at_environment.spv")
    inputs.files(input, fileTree("$shaderDir/include") { include("*.glsl") })
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileSharcResolveShader = tasks.register<Exec>("compileSharcResolveShader") {
    val shaderDir = file("src/main/resources/assets/lumina/shaders")
    val input = file("$shaderDir/sharc_resolve.comp")
    val output = file("$shaderDir/sharc_resolve.spv")
    inputs.files(input, fileTree("$shaderDir/include") { include("*.glsl") })
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileSkyCacheShader = tasks.register<Exec>("compileSkyCacheShader") {
    val shaderDir = file("src/main/resources/assets/lumina/shaders")
    val input = file("$shaderDir/sky_cache_build.comp")
    val output = file("$shaderDir/sky_cache_build.spv")
    inputs.files(input, fileTree("$shaderDir/include") { include("*.glsl") })
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileRrDisocclusionShader = tasks.register<Exec>("compileRrDisocclusionShader") {
    val shaderDir = file("src/main/resources/assets/lumina/shaders")
    val input = file("$shaderDir/rr_disocclusion.comp")
    val output = file("$shaderDir/rr_disocclusion.spv")
    inputs.files(input, fileTree("$shaderDir/include") { include("*.glsl") })
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileExposureMeterShader = tasks.register<Exec>("compileExposureMeterShader") {
    val input = file("src/main/resources/assets/lumina/shaders/exposure_meter.comp")
    val output = file("src/main/resources/assets/lumina/shaders/exposure_meter.spv")
    inputs.file(input)
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", input, "-o", output)
}

val compileInstanceAnchorShiftShader = tasks.register<Exec>("compileInstanceAnchorShiftShader") {
    val input = file("src/main/resources/assets/lumina/shaders/cs_shift_instances.comp")
    val output = file("src/main/resources/assets/lumina/shaders/cs_shift_instances.spv")
    inputs.file(input)
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-fshader-stage=compute", input, "-o", output)
}

val compileHwTakerProfileShader = tasks.register<Exec>("compileHwTakerProfileShader") {
    val shaderDir = file("src/main/resources/assets/lumina/shaders")
    val input = file("src/main/resources/assets/lumina/shaders/taker_gi_hw.comp")
    val output = file("src/main/resources/assets/lumina/shaders/taker_gi_profile.spv")
    inputs.files(input, fileTree("$shaderDir/include") { include("*.glsl") })
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", "-DLUMINA_PROFILE_TAKER=1", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}


val compileOpacityMicromapTestShader = tasks.register<Exec>("compileOpacityMicromapTestShader") {
    val input = file("src/test/shaders/opacity_micromap.comp")
    val output = layout.buildDirectory.file("opacity_micromap_test.spv")
    inputs.file(input)
    outputs.file(output)
    commandLine(resolveGlslc(), "--target-env=vulkan1.3", "--target-spv=spv1.6", "-O", input, "-o", output.get().asFile)
}

tasks.register<Test>("testDynamicSceneVulkan") {
    group = "verification"
    description = "Checks direct geometry, scene ownership and dynamic updates on real Vulkan"
    dependsOn(tasks.testClasses)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter.includeTestsMatching("*DynamicSceneVulkanTest")
    environment("LUMINA_TEST_VULKAN", "1")
    val implicitLayers = layout.buildDirectory.dir("dynamic-scene-empty-implicit-layers")
    doFirst { implicitLayers.get().asFile.mkdirs() }
    environment("VK_IMPLICIT_LAYER_PATH", implicitLayers.get().asFile.absolutePath)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.register<Test>("testOpacityMicromaps") {
    group = "verification"
    description = "Checks foliage coverage and candidate reduction on Vulkan with synchronization validation"
    dependsOn(compileOpacityMicromapTestShader, tasks.testClasses)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter.includeTestsMatching("*OpacityMicromapVulkanTest")
    environment("LUMINA_TEST_VULKAN", "1")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.processResources {
	val version = version
	inputs.property("version", version)
	dependsOn(
		compileExposureMeterShader,
        compileRrDisocclusionShader,
		compileInstanceAnchorShiftShader,
        compileNeeAtPrepareShader,
        compileNeeAtEnvironmentShader,
        compileSkyCacheShader,
        compileSharcResolveShader,
        compileHwTakerProfileShader,
		compileHwTakerShader,
	)

	filesMatching("fabric.mod.json") {
		expand("version" to version)
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.release = 25
}

loom {
	runs {
		create("profilePipeline") {
			client()
		}
		create("reference") {
			client()
		}
	}
}

// Loom re-fetches every missing asset object (e.g. an unused language file) on each launch, which
// stalls runs on a slow connection. Download only when this Minecraft version has no asset index
// yet, or when forced with -Plumina.downloadAssets=true.
tasks.matching { it.name == "downloadAssets" }.configureEach {
	val forced = providers.gradleProperty("lumina.downloadAssets").orNull == "true"
	val mcVersion = providers.gradleProperty("minecraft_version").get()
	val indexes = gradle.gradleUserHomeDir.resolve("caches/fabric-loom/assets/indexes")
	onlyIf { forced || indexes.listFiles { file -> file.name.startsWith("$mcVersion-") }.isNullOrEmpty() }
}

tasks.withType<JavaExec>().matching { it.name.startsWith("runClient") || it.name == "runProfilePipeline" || it.name == "runReference" }.configureEach {
	workingDir = file("run")
	val dlssData = file("../mc-dlss/build/dlss-data")
	dependsOn(gradle.includedBuild("mc-dlss").task(":streamline:provisionStreamlineSdk"))
	providers.gradleProperty("devauth.enabled").orNull?.let { systemProperty("devauth.enabled", it) }
	// Driver register/spill statistics per Lumina compute pipeline, logged as "lumina-pipeline".
	providers.gradleProperty("profile.pipelineStats").orNull?.let { systemProperty("lumina.profile.pipelineStats", it) }
	// VK_EXT_device_fault details in device-lost reports (GpuBreadcrumbs). On for dev runs; -Plumina.debug.deviceFault=false disables.
	systemProperty("lumina.debug.deviceFault", providers.gradleProperty("lumina.debug.deviceFault").getOrElse("true"))
	// Process/heap/NMT memory line every N seconds in run/logs (MemoryLog); -Plumina.memoryLog=0 disables.
	systemProperty("lumina.memoryLog", providers.gradleProperty("lumina.memoryLog").getOrElse("30"))
	if (providers.gradleProperty("lumina.nmt").orNull == "true") jvmArgs("-XX:NativeMemoryTracking=summary")
	providers.gradleProperty("devauth.account").orNull?.let { systemProperty("devauth.account", it) }
	providers.gradleProperty("devauth.microsoft.oauth2.grant-flow").orNull?.let {
		systemProperty("devauth.microsoft.oauth2.grant-flow", it)
	}
	val diagnosticRun = name == "runReference" || name == "runProfilePipeline"
	val heap = providers.gradleProperty("lumina.clientHeap").orNull ?: if (diagnosticRun) "3G" else "6G"
	jvmArgs("--enable-native-access=ALL-UNNAMED", "-Xmx$heap", if (diagnosticRun) "-Xms512M" else "-Xms2G")
	systemProperty("oshi.os.windows.hkeyperfdata", "false")
	systemProperty("MC_DEBUG_ENABLED", "true")
	systemProperty("MC_DEBUG_HOTKEYS", "true")
	args("--graphicsBackend", "vulkan")
	//args("--quickPlaySingleplayer", "ray-tracing-test-place")
	// Temporary device-loss probes; enable each independently with a Gradle property.
	systemProperty("mc.dlss.sdk-path", dlssData.absolutePath)
	systemProperty("mc.dlss.data-path", dlssData.absolutePath)
	for (name in listOf("enabled", "mode", "preset", "rr-preset", "output-width", "output-height", "debug-log", "legacy-present", "profile-present-alternate")) {
		providers.gradleProperty("mc.dlss.$name").orNull?.let { systemProperty("mc.dlss.$name", it) }
	}
	// Streamline/DLSS often breaks or poisons RenderDoc Vulkan captures unless forced on.
	if (name == "runClientRenderDoc" && providers.gradleProperty("mc.dlss.enabled").orNull == null) {
		systemProperty("mc.dlss.enabled", "false")
	}
	if (name == "runProfilePipeline") {
		systemProperty("lumina.profile.directory", file("build/reports/gpu").absolutePath)
		systemProperty("lumina.profile.delaySeconds", providers.gradleProperty("profile.delaySeconds").orNull ?: "0")
		// Wait for manual world entry, then include startup frames without settling or warmup.
		systemProperty("lumina.profile.warmup", providers.gradleProperty("profile.warmup").orNull ?: "0")
		systemProperty("lumina.profile.frames", providers.gradleProperty("profile.frames").orNull ?: "6000")
		providers.gradleProperty("profile.taker").orNull?.let { systemProperty("lumina.profile.taker", it) }
	}
	// Converged reference + NEE-AT scoring, see ReferenceScenario. -Preference.views="x,y,z,yaw,pitch;..."
	if (name == "runReference") {
		val world = providers.gradleProperty("reference.world").orNull?.trim('"', '\'') ?: "ray-tracing-test-place"
		args("--quickPlaySingleplayer", world)
		systemProperty("lumina.reference.directory", file("build/reports/reference").absolutePath)
		for (name in listOf("frames", "measure", "warmup", "settleSeconds", "perf", "time", "views", "configs", "motion", "strafe", "strafeFrames")) {
			providers.gradleProperty("reference.$name").orNull?.let { systemProperty("lumina.reference.$name", it) }
		}
		// Shader-clock taker stages (TakerProfiler) alongside: -Pprofile.taker=true writes build/reports/gpu.
		if (providers.gradleProperty("profile.taker").orNull == "true") {
			systemProperty("lumina.profile.taker", "true")
			systemProperty("lumina.profile.directory", file("build/reports/gpu").absolutePath)
			systemProperty("lumina.profile.frames", providers.gradleProperty("profile.frames").orNull ?: "300")
			// Keep the capture inside the settle phase, after world load and streaming.
			providers.gradleProperty("profile.warmup").orNull?.let { systemProperty("lumina.profile.warmup", it) }
		}
	}
}

val profilePipeline = tasks.register("profilePipeline") {
	group = "verification"
	description = "Records 6000 world frames from manual world entry to build/reports/gpu"
	dependsOn("runProfilePipeline")
}

// Prefer the registered tools/ RenderDoc 1.45 over Loom's bundled 1.37 so capture UI and
// VK_LAYER_RENDERDOC_Capture stay on the same build (system layer already points here).
val renderDocHome = layout.projectDirectory.dir("tools/renderdoc/RenderDoc_1.45_64")
val renderDocCmd = renderDocHome.file("renderdoccmd.exe")
val renderDocUi = renderDocHome.file("qrenderdoc.exe")
val renderDocCaptureTemplate = layout.projectDirectory.file("run/renderdoc/lumina")

val ensureRenderDoc = tasks.register("ensureRenderDoc") {
	group = "fabric"
	description = "Downloads RenderDoc 1.45 into tools/renderdoc if renderdoccmd.exe is missing"
	outputs.file(renderDocCmd)
	doLast {
		val cmd = renderDocCmd.asFile
		if (cmd.isFile) return@doLast
		val zip = temporaryDir.resolve("RenderDoc_1.45_64.zip")
		val mirror = URI.create("https://renderdoc.org/stable/1.45/RenderDoc_1.45_64.zip").toURL()
		logger.lifecycle("Downloading RenderDoc 1.45 from {}", mirror)
		mirror.openStream().use { input -> zip.outputStream().use(input::copyTo) }
		project.copy {
			from(zipTree(zip))
			into(layout.projectDirectory.dir("tools/renderdoc"))
		}
		check(cmd.isFile) { "RenderDoc extract failed: missing ${cmd.absolutePath}" }
	}
}

tasks.named<RenderDocRunTask>("runClientRenderDoc").configure {
	dependsOn(ensureRenderDoc)
	renderDocExecutable.set(renderDocCmd)
	renderDocArgs.addAll(
		"--capture-file",
		renderDocCaptureTemplate.asFile.absolutePath,
		"--opt-hook-children",
	)
	doFirst {
		renderDocCaptureTemplate.asFile.parentFile.mkdirs()
		// Loom 1.18 RenderDocRunTask.exec() uses getAllJvmArgs() (@argFile) but never calls
		// AbstractRunTask.writeArgFile(), so Java fails with "could not open .../argFiles/...".
		val writeArgFile = generateSequence(javaClass as Class<*>?) { it.superclass }
			.mapNotNull { type -> runCatching { type.getDeclaredMethod("writeArgFile") }.getOrNull() }
			.firstOrNull()
			?: error("Loom AbstractRunTask.writeArgFile not found; update the RenderDoc workaround")
		writeArgFile.isAccessible = true
		writeArgFile.invoke(this)
	}
}

tasks.named<RenderDocRunUITask>("startRenderDocUI").configure {
	dependsOn(ensureRenderDoc)
	renderDocExecutable.set(renderDocUi)
}

tasks.register("verifyRenderDoc") {
	group = "verification"
	description = "Checks that RenderDoc 1.45 exists and its Vulkan capture layer is registered"
	dependsOn(ensureRenderDoc)
	doLast {
		val cmd = renderDocCmd.asFile
		check(cmd.isFile) { "RenderDoc missing at ${cmd.absolutePath}; run ensureRenderDoc" }
		val process = ProcessBuilder(cmd.absolutePath, "vulkanlayer", "--explain")
			.redirectErrorStream(true)
			.start()
		val result = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText().trim()
		process.waitFor()
		logger.lifecycle(result.ifEmpty { "(no output from vulkanlayer --explain)" })
		check(result.contains("correctly registered")) {
			"RenderDoc Vulkan layer is not registered for ${cmd.parentFile.absolutePath}. " +
				"As Administrator run: \"${cmd.absolutePath}\" vulkanlayer --register --system"
		}
	}
}

fun resolveNgfx(): File {
	val env = System.getenv("NSIGHT_GRAPHICS") ?: System.getenv("NSIGHT_GRAPHICS_HOME")
	val candidates = mutableListOf<File>()
	if (env != null) {
		candidates += file("$env/host/windows-desktop-nomad-x64/ngfx.exe")
		candidates += file("$env/ngfx.exe")
	}
	val defaultProgramFiles = file("C:/Program Files/NVIDIA Corporation")
	if (defaultProgramFiles.isDirectory) {
		val nsightDirs = defaultProgramFiles.listFiles { f -> f.isDirectory && f.name.startsWith("Nsight Graphics") }
			?.sortedByDescending { it.name }
		nsightDirs?.forEach { dir ->
			candidates += file("${dir.absolutePath}/host/windows-desktop-nomad-x64/ngfx.exe")
		}
	}
	return candidates.firstOrNull { it.isFile }
		?: error("NVIDIA Nsight Graphics (ngfx.exe) not found. Set NSIGHT_GRAPHICS environment variable or install Nsight Graphics.")
}

fun resolveNgfxUi(): File {
	val ngfx = resolveNgfx()
	val ui = file("${ngfx.parentFile.absolutePath}/ngfx-ui.exe")
	check(ui.isFile) { "ngfx-ui.exe not found at ${ui.absolutePath}" }
	return ui
}

val profileNsight = tasks.register("profileNsight") {
	group = "verification"
	description = "Runs the client under NVIDIA Nsight Graphics GPU Trace Profiler and auto-exports metrics"
	dependsOn(
		tasks.named("classes"),
		tasks.named("processResources"),
		tasks.named("configureClientLaunch"),
		gradle.includedBuild("mc-dlss").task(":streamline:provisionStreamlineSdk"),
		gradle.includedBuild("mc-dlss").task(":streamline:buildNativeDlss"),
	)
	doLast {
		// -Pnsight.task=runReference traces a fixed reference view (its -Preference.* flags apply).
		val runTask = tasks.named<JavaExec>(providers.gradleProperty("nsight.task").getOrElse("runProfilePipeline")).get()
		val writeArgFile = generateSequence(runTask.javaClass as Class<*>?) { it.superclass }
			.mapNotNull { type -> runCatching { type.getDeclaredMethod("writeArgFile") }.getOrNull() }
			.firstOrNull()
		writeArgFile?.let {
			it.isAccessible = true
			it.invoke(runTask)
		}

		val rawArgs = mutableListOf<String>()
		for (arg in runTask.allJvmArgs) {
			if (arg.startsWith("@")) {
				val argPath = file(arg.substring(1))
				if (argPath.isFile) {
					rawArgs.addAll(argPath.readLines(StandardCharsets.UTF_8))
				} else {
					rawArgs.add(arg)
				}
			} else {
				rawArgs.add(arg)
			}
		}
		rawArgs.removeIf { it.contains("lumina.profile.directory") }
		rawArgs.add(runTask.mainClass.get())
		rawArgs.addAll(runTask.args)

		val gameDir = file("run")
		rawArgs.add("--gameDir")
		rawArgs.add(gameDir.absolutePath)

		val worldName = providers.gradleProperty("nsight.world").orNull
			?: providers.gradleProperty("quickPlay").orNull
			?: providers.gradleProperty("profile.world").orNull?.trim('"', '\'')
			?: "ray-tracing-test-place"
		val existingQuickPlayIdx = rawArgs.indexOf("--quickPlaySingleplayer")
		if (existingQuickPlayIdx >= 0 && existingQuickPlayIdx + 1 < rawArgs.size) {
			rawArgs.removeAt(existingQuickPlayIdx + 1)
			rawArgs.removeAt(existingQuickPlayIdx)
		}
		if (worldName.isNotEmpty() && worldName != "none") {
			rawArgs.add("--quickPlaySingleplayer")
			rawArgs.add(worldName)
		}

		val width = providers.gradleProperty("nsight.width").getOrElse("2560")
		val height = providers.gradleProperty("nsight.height").getOrElse("1440")
		rawArgs.add("--width")
		rawArgs.add(width)
		rawArgs.add("--height")
		rawArgs.add(height)

		if (providers.gradleProperty("profile.skipAtlasAnimation").orNull == "true") {
			rawArgs.add(0, "-Dlumina.profile.skipAtlasAnimation=true")
		}

		val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy_MM_dd_HH_mm_ss"))
		val traceName = providers.gradleProperty("nsight.name").getOrElse("nsight-trace-$timestamp")
		val scratchDir = file(".scratch").apply { mkdirs() }
		val javaArgFile = File(scratchDir, "${traceName}-java.args")
		javaArgFile.writeText(
			rawArgs.joinToString("\n") { "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"" },
			StandardCharsets.UTF_8
		)

		val reportsDir = file("docs/reports/$traceName").apply { mkdirs() }
		val delayMs = providers.gradleProperty("nsight.delayMs").orNull
			?: providers.gradleProperty("profile.delaySeconds").map { (it.toLong() * 1000).toString() }.orNull
			?: "60000"
		val durationMs = providers.gradleProperty("nsight.durationMs").getOrElse("500")

		val ngfxExe = resolveNgfx()
		val javaExe = runTask.javaLauncher.get().executablePath.asFile.absolutePath

		logger.lifecycle("================================================================================")
		logger.lifecycle("Launching Nsight Graphics GPU Trace Profiler")
		logger.lifecycle("  Executable: {}", javaExe)
		logger.lifecycle("  Trace Name: {}", traceName)
		logger.lifecycle("  Output Dir: {}", reportsDir.absolutePath)
		logger.lifecycle("  Delay:      {} ms", delayMs)
		logger.lifecycle("  Duration:   {} ms", durationMs)
		logger.lifecycle("================================================================================")

		val ngfxArgs = listOf(
			"--activity", "GPU Trace Profiler",
			"--exe", javaExe,
			"--dir", gameDir.absolutePath,
			"--args", "@${javaArgFile.absolutePath}",
			"--start-after-ms", delayMs,
			"--max-duration-ms", durationMs,
			"--set-gpu-clocks", "unaltered",
			"--no-timeout",
			"--disable-collect-shader-pipelines",
			"--trace-timeout", "300",
			"--allocated-event-buffer-memory-kb", "40000",
			"--allocated-timestamps", "400000",
			"--auto-export",
			"--output-dir", reportsDir.absolutePath,
		)

		val runLog = File(reportsDir, "ngfx-run.log")
		val process = ProcessBuilder(listOf(ngfxExe.absolutePath) + ngfxArgs)
			.directory(gameDir)
			.redirectOutput(ProcessBuilder.Redirect.to(runLog))
			.redirectError(ProcessBuilder.Redirect.appendTo(runLog))
			.start()

		var lastLoggedLine = 0
		val delay = delayMs.toLong()
		val duration = durationMs.toLong()
		val maxWaitMs = delay + duration + 180_000L
		val startTime = System.currentTimeMillis()
		var traceFoundTime = 0L

		fun pumpLog() {
			if (runLog.isFile) {
				val lines = runCatching { runLog.readLines(StandardCharsets.UTF_8) }.getOrNull() ?: return
				while (lastLoggedLine < lines.size) {
					logger.lifecycle("[ngfx] {}", lines[lastLoggedLine++])
				}
			}
		}

		while (process.isAlive) {
			Thread.sleep(2000)
			pumpLog()

			val traces = reportsDir.listFiles { f -> f.name.endsWith(".ngfx-gputrace") }
			if (!traces.isNullOrEmpty()) {
				if (traceFoundTime == 0L) {
					traceFoundTime = System.currentTimeMillis()
					logger.lifecycle("Found GPU trace file: {}. Waiting for auto-export completion...", traces.first().name)
				} else if (System.currentTimeMillis() - traceFoundTime > 60_000L) {
					logger.lifecycle("Auto-export window elapsed. Terminating profiling session...")
					process.descendants().forEach { runCatching { it.destroy() } }
					process.destroy()
					break
				}
			}

			val elapsed = System.currentTimeMillis() - startTime
			if (elapsed > maxWaitMs) {
				logger.warn("Nsight capture timed out after {} ms. Terminating...", elapsed)
				process.descendants().forEach { runCatching { it.destroy() } }
				process.destroy()
				break
			}
		}

		if (process.isAlive) {
			process.waitFor(5, TimeUnit.SECONDS)
			if (process.isAlive) {
				process.descendants().forEach { runCatching { it.destroyForcibly() } }
				process.destroyForcibly()
			}
		}
		pumpLog()
		val exitCode = if (process.isAlive) -1 else process.exitValue()
		logger.lifecycle("Nsight session finished (code {})", exitCode)

		val traceFile = reportsDir.listFiles { f -> f.name.endsWith(".ngfx-gputrace") }?.firstOrNull()
		check(traceFile != null) { "GPU trace file was not generated in ${reportsDir.absolutePath}. Check ${runLog.name}" }

		if (providers.gradleProperty("nsight.openUi").orNull == "true") {
			logger.lifecycle("Opening trace in Nsight Graphics UI: {}", traceFile.name)
			ProcessBuilder(resolveNgfxUi().absolutePath, traceFile.absolutePath).start()
		}
	}
}

val startNsightUI = tasks.register("startNsightUI") {
	group = "verification"
	description = "Launches the NVIDIA Nsight Graphics UI"
	doLast {
		val uiExe = resolveNgfxUi()
		val traceArg = providers.gradleProperty("nsight.trace").orNull
		val command = if (traceArg != null) listOf(uiExe.absolutePath, file(traceArg).absolutePath)
			else listOf(uiExe.absolutePath)
		logger.lifecycle("Launching Nsight Graphics UI...")
		ProcessBuilder(command).start()
	}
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

val cleanReports = tasks.register("cleanReports") {
	group = "verification"
	description = "Removes heavy binary traces and raw telemetry dumps from docs/reports/"
	doLast {
		val reportsDir = file("docs/reports")
		if (reportsDir.isDirectory) {
			reportsDir.listFiles()?.forEach { file ->
				if (file.isDirectory && file.name.startsWith("nsight-")) {
					file.deleteRecursively()
				} else if (file.isFile && (file.name.endsWith("-events.json") || file.name.endsWith("-full.json") || file.name.endsWith("-samples.json") || file.name.endsWith(".jfr"))) {
					file.delete()
				}
			}
			logger.lifecycle("Cleaned heavy traces and dumps from docs/reports/")
		}
	}
}

val cleanCaptures = tasks.register("cleanCaptures") {
	group = "verification"
	description = "Removes RenderDoc .rdc frame captures from run/renderdoc"
	doLast {
		val renderDocDir = file("run/renderdoc")
		if (renderDocDir.isDirectory) {
			renderDocDir.listFiles { _, name -> name.endsWith(".rdc") }?.forEach { it.delete() }
			logger.lifecycle("Cleaned RenderDoc captures from run/renderdoc/")
		}
	}
}

val cleanScreenshots = tasks.register("cleanScreenshots") {
	group = "verification"
	description = "Removes screenshots from run/screenshots"
	doLast {
		val screenshotsDir = file("run/screenshots")
		if (screenshotsDir.isDirectory) {
			screenshotsDir.listFiles()?.forEach { it.deleteRecursively() }
			logger.lifecycle("Cleaned screenshots from run/screenshots/")
		}
	}
}

val cleanTestWorlds = tasks.register("cleanTestWorlds") {
	group = "verification"
	description = "Removes duplicate Codex Streaming Verification worlds from run/saves"
	doLast {
		val savesDir = file("run/saves")
		if (savesDir.isDirectory) {
			savesDir.listFiles { _, name -> name.startsWith("Codex Streaming Verification") }?.forEach {
				it.deleteRecursively()
			}
			logger.lifecycle("Cleaned duplicate verification worlds from run/saves/")
		}
	}
}

val cleanAllGarbage = tasks.register("cleanAllGarbage") {
	group = "verification"
	description = "Runs all Lumina cleanup maintenance tasks to reclaim disk space"
	dependsOn(cleanReports, cleanCaptures, cleanScreenshots, cleanTestWorlds)
}

