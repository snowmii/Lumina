import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

val renderDocVersion = providers.gradleProperty("renderdoc_version").getOrElse("1.45")
val renderDocRoot = layout.projectDirectory.dir("tools/renderdoc")
val renderDocHome = renderDocRoot.dir("RenderDoc_${renderDocVersion}_64")
val renderDocCmd = renderDocHome.file("renderdoccmd.exe")
val renderDocUi = renderDocHome.file("qrenderdoc.exe")
val renderDocCaptureTemplate = layout.projectDirectory.file("run/renderdoc/lumina")

fun invokeLoomWriteArgFile(task: Task) {
    val writeArgFile = generateSequence(task.javaClass as Class<*>?) { it.superclass }
        .mapNotNull { type -> runCatching { type.getDeclaredMethod("writeArgFile") }.getOrNull() }
        .firstOrNull()
        ?: error("Loom AbstractRunTask.writeArgFile not found on ${task.javaClass.name}")
    writeArgFile.isAccessible = true
    writeArgFile.invoke(task)
}

extra["renderDocCmd"] = renderDocCmd
extra["renderDocUi"] = renderDocUi
extra["renderDocCaptureTemplate"] = renderDocCaptureTemplate
extra["invokeLoomWriteArgFile"] = { task: Task -> invokeLoomWriteArgFile(task) }

tasks.register("profilePipeline") {
    group = "verification"
    description = "Records 6000 world frames from manual world entry to build/reports/gpu"
    dependsOn("runProfilePipeline")
}

val ensureRenderDoc = tasks.register("ensureRenderDoc") {
    group = "fabric"
    description = "Downloads RenderDoc $renderDocVersion into tools/renderdoc if renderdoccmd.exe is missing"
    outputs.file(renderDocCmd)
    doLast {
        val cmd = renderDocCmd.asFile
        if (cmd.isFile) return@doLast
        val archiveName = "RenderDoc_${renderDocVersion}_64.zip"
        val zip = temporaryDir.resolve(archiveName)
        val mirror = URI.create("https://renderdoc.org/stable/$renderDocVersion/$archiveName").toURL()
        logger.lifecycle("Downloading RenderDoc {} from {}", renderDocVersion, mirror)
        mirror.openStream().use { input -> zip.outputStream().use(input::copyTo) }
        copy {
            from(zipTree(zip))
            into(renderDocRoot)
        }
        check(cmd.isFile) { "RenderDoc extract failed: missing ${cmd.absolutePath}" }
    }
}

tasks.register("verifyRenderDoc") {
    group = "verification"
    description = "Checks that RenderDoc $renderDocVersion exists and its Vulkan capture layer is registered"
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
    val explicitHome = providers.gradleProperty("nsight.home").orNull
        ?: System.getenv("NSIGHT_GRAPHICS")
        ?: System.getenv("NSIGHT_GRAPHICS_HOME")
    val candidates = buildList {
        explicitHome?.takeIf(String::isNotBlank)?.let { home ->
            add(file("$home/host/windows-desktop-nomad-x64/ngfx.exe"))
            add(file("$home/ngfx.exe"))
        }
        val programFiles = System.getenv("ProgramFiles") ?: "${System.getenv("SystemDrive") ?: "C:"}/Program Files"
        val nvidiaDir = file("$programFiles/NVIDIA Corporation")
        if (nvidiaDir.isDirectory) {
            nvidiaDir.listFiles { f -> f.isDirectory && f.name.startsWith("Nsight Graphics") }
                ?.sortedByDescending(File::getName)
                ?.forEach { dir -> add(dir.resolve("host/windows-desktop-nomad-x64/ngfx.exe")) }
        }
    }
    return candidates.firstOrNull(File::isFile)
        ?: error("NVIDIA Nsight Graphics (ngfx.exe) not found. Set NSIGHT_GRAPHICS or -Pnsight.home.")
}

fun resolveNgfxUi(): File {
    val ui = resolveNgfx().parentFile.resolve("ngfx-ui.exe")
    check(ui.isFile) { "ngfx-ui.exe not found at ${ui.absolutePath}" }
    return ui
}

fun terminateProcessTree(process: Process, force: Boolean = false) {
    process.descendants().forEach { runCatching { if (force) it.destroyForcibly() else it.destroy() } }
    if (force) process.destroyForcibly() else process.destroy()
}

tasks.register("profileNsight") {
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
        val runTask = tasks.named<JavaExec>(providers.gradleProperty("nsight.task").getOrElse("runProfilePipeline")).get()
        invokeLoomWriteArgFile(runTask)

        val rawArgs = mutableListOf<String>()
        for (arg in runTask.allJvmArgs) {
            val expanded = if (arg.startsWith("@")) file(arg.substring(1)).takeIf(File::isFile) else null
            if (expanded != null) {
                rawArgs.addAll(expanded.readLines(StandardCharsets.UTF_8))
            } else {
                rawArgs.add(arg)
            }
        }
        rawArgs.removeIf { it.contains("lumina.profile.directory") }
        rawArgs.removeIf { it.startsWith("-Dlumina.debug.gpuMarkers=") }
        rawArgs.add("-Dlumina.debug.gpuMarkers=true")
        rawArgs.add(runTask.mainClass.get())
        rawArgs.addAll(runTask.args)
        if ("--renderDebugLabels" !in runTask.args) rawArgs.add("--renderDebugLabels")

        val gameDir = layout.projectDirectory.dir("run").asFile
        rawArgs.addAll(listOf("--gameDir", gameDir.absolutePath))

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
            rawArgs.addAll(listOf("--quickPlaySingleplayer", worldName))
        }

        val width = providers.gradleProperty("nsight.width").getOrElse("2560")
        val height = providers.gradleProperty("nsight.height").getOrElse("1440")
        rawArgs.addAll(listOf("--width", width, "--height", height))

        if (providers.gradleProperty("profile.skipAtlasAnimation").orNull == "true") {
            rawArgs.add(0, "-Dlumina.profile.skipAtlasAnimation=true")
        }

        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy_MM_dd_HH_mm_ss"))
        val traceName = providers.gradleProperty("nsight.name").getOrElse("nsight-trace-$timestamp")
        val argDir = layout.buildDirectory.dir("tmp/nsight").get().asFile.apply { mkdirs() }
        val javaArgFile = argDir.resolve("$traceName-java.args")
        javaArgFile.writeText(
            rawArgs.joinToString("\n") { "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"" },
            StandardCharsets.UTF_8,
        )

        val reportsDir = layout.projectDirectory.dir("docs/reports/$traceName").asFile.apply { mkdirs() }
        val delayMs = providers.gradleProperty("nsight.delayMs").orNull
            ?: providers.gradleProperty("profile.delaySeconds").map { (it.toLong() * 1000).toString() }.orNull
            ?: "60000"
        val durationMs = providers.gradleProperty("nsight.durationMs").getOrElse("500")

        val ngfxExe = resolveNgfx()
        val javaExe = runTask.javaLauncher.get().executablePath.asFile.absolutePath

        logger.lifecycle("Launching Nsight Graphics GPU Trace Profiler")
        logger.lifecycle("  Executable: {}", javaExe)
        logger.lifecycle("  Trace Name: {}", traceName)
        logger.lifecycle("  Output Dir: {}", reportsDir.absolutePath)
        logger.lifecycle("  Delay:      {} ms, Duration: {} ms", delayMs, durationMs)

        val shaderProfiler = providers.gradleProperty("nsight.shaderProfiler").orNull == "true"
        val collectShaderPipelines = providers.gradleProperty("nsight.collectShaderPipelines")
            .map(String::toBoolean).getOrElse(shaderProfiler)
        val ngfxArgs = buildList {
            addAll(
                listOf(
                    "--activity", "GPU Trace Profiler",
                    "--exe", javaExe,
                    "--dir", gameDir.absolutePath,
                    "--args", "@${javaArgFile.absolutePath}",
                    "--start-after-ms", delayMs,
                    "--max-duration-ms", durationMs,
                    "--set-gpu-clocks", "unaltered",
                    "--no-timeout",
                ),
            )
            if (shaderProfiler) add("--real-time-shader-profiler")
            if (!collectShaderPipelines) add("--disable-collect-shader-pipelines")
            addAll(
                listOf(
                    "--trace-timeout", "300",
                    "--allocated-event-buffer-memory-kb", "40000",
                    "--allocated-timestamps", "400000",
                    "--auto-export",
                    "--output-dir", reportsDir.absolutePath,
                ),
            )
        }

        val runLog = reportsDir.resolve("ngfx-run.log")
        val process = ProcessBuilder(listOf(ngfxExe.absolutePath) + ngfxArgs)
            .directory(gameDir)
            .redirectOutput(ProcessBuilder.Redirect.to(runLog))
            .redirectError(ProcessBuilder.Redirect.appendTo(runLog))
            .start()

        var lastLoggedLine = 0
        val maxWaitMs = delayMs.toLong() + durationMs.toLong() + 180_000L
        val startTime = System.currentTimeMillis()
        var traceFoundTime = 0L

        fun pumpLog() {
            if (!runLog.isFile) return
            val lines = runCatching { runLog.readLines(StandardCharsets.UTF_8) }.getOrNull() ?: return
            while (lastLoggedLine < lines.size) {
                logger.lifecycle("[ngfx] {}", lines[lastLoggedLine++])
            }
        }

        while (process.isAlive) {
            Thread.sleep(2000)
            pumpLog()

            val traces = reportsDir.listFiles { f -> f.name.endsWith(".ngfx-gputrace") }
            if (!traces.isNullOrEmpty()) {
                if (traceFoundTime == 0L) {
                    traceFoundTime = System.currentTimeMillis()
                    logger.lifecycle("Found GPU trace: {}. Waiting for auto-export...", traces.first().name)
                } else if (System.currentTimeMillis() - traceFoundTime > 60_000L) {
                    logger.lifecycle("Auto-export window elapsed. Terminating profiling session...")
                    terminateProcessTree(process)
                    break
                }
            }

            val elapsed = System.currentTimeMillis() - startTime
            if (elapsed > maxWaitMs) {
                logger.warn("Nsight capture timed out after {} ms. Terminating...", elapsed)
                terminateProcessTree(process)
                break
            }
        }

        if (process.isAlive) {
            process.waitFor(5, TimeUnit.SECONDS)
            if (process.isAlive) terminateProcessTree(process, force = true)
        }
        pumpLog()
        logger.lifecycle("Nsight session finished (code {})", if (process.isAlive) -1 else process.exitValue())

        val traceFile = reportsDir.listFiles { f -> f.name.endsWith(".ngfx-gputrace") }?.firstOrNull()
        check(traceFile != null) { "GPU trace file was not generated in ${reportsDir.absolutePath}. Check ${runLog.name}" }

        if (providers.gradleProperty("nsight.openUi").orNull == "true") {
            logger.lifecycle("Opening trace in Nsight Graphics UI: {}", traceFile.name)
            ProcessBuilder(resolveNgfxUi().absolutePath, traceFile.absolutePath).start()
        }
    }
}

tasks.register("startNsightUI") {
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

tasks.register("cleanReports") {
    group = "verification"
    description = "Removes heavy binary traces and raw telemetry dumps from docs/reports/"
    doLast {
        val reportsDir = layout.projectDirectory.dir("docs/reports").asFile
        if (!reportsDir.isDirectory) return@doLast
        reportsDir.listFiles()?.forEach { entry ->
            when {
                entry.isDirectory && entry.name.startsWith("nsight-") -> entry.deleteRecursively()
                entry.isFile && (
                    entry.name.endsWith("-events.json") ||
                        entry.name.endsWith("-full.json") ||
                        entry.name.endsWith("-samples.json") ||
                        entry.name.endsWith(".jfr")
                    ) -> entry.delete()
            }
        }
        logger.lifecycle("Cleaned heavy traces and dumps from docs/reports/")
    }
}
