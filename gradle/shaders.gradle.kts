import java.io.File

val shaderDir = layout.projectDirectory.dir("src/main/resources/assets/lumina/shaders")
val shaderOutputDir = layout.buildDirectory.dir("generated/shaders/assets/lumina/shaders")
val shaderIncludes = fileTree(shaderDir.dir("include")) { include("*.glsl") }

fun resolveGlslc(): File {
    providers.gradleProperty("glslc").orNull?.takeIf(String::isNotBlank)?.let { return file(it) }

    val candidates = buildList {
        System.getenv("VULKAN_SDK")?.takeIf(String::isNotBlank)?.let { sdk ->
            add(file("$sdk/Bin/glslc.exe"))
            add(file("$sdk/bin/glslc.exe"))
            add(file("$sdk/bin/glslc"))
        }
        val vulkanRoot = file("${System.getenv("SystemDrive") ?: "C:"}/VulkanSDK")
        if (vulkanRoot.isDirectory) {
            vulkanRoot.listFiles(File::isDirectory)
                ?.sortedByDescending(File::getName)
                ?.forEach { versionDir ->
                    add(versionDir.resolve("Bin/glslc.exe"))
                    add(versionDir.resolve("bin/glslc.exe"))
                }
        }
    }
    return candidates.firstOrNull(File::isFile) ?: file("glslc")
}

fun registerShader(
    taskName: String,
    sourceName: String,
    stage: String,
    outputName: String,
    defines: List<String> = emptyList(),
    withIncludes: Boolean = true,
): TaskProvider<Exec> = tasks.register<Exec>(taskName) {
    val input = shaderDir.file(sourceName).asFile
    val output = shaderOutputDir.map { it.file(outputName) }
    inputs.file(input)
    if (withIncludes) inputs.files(shaderIncludes)
    inputs.property("stage", stage)
    if (defines.isNotEmpty()) inputs.property("defines", defines.joinToString(","))
    outputs.file(output)
    doFirst { output.get().asFile.parentFile.mkdirs() }

    val argsList = buildList {
        add(resolveGlslc().path)
        add("--target-env=vulkan1.2")
        add("--target-spv=spv1.5")
        add("-O")
        add("-fshader-stage=$stage")
        if (withIncludes) {
            add("-I")
            add(shaderDir.asFile.path)
        }
        defines.forEach { add("-D$it") }
        add(input.path)
        add("-o")
        add(output.get().asFile.path)
    }
    commandLine(argsList)
}

fun registerComputeShader(
    taskName: String,
    sourceName: String,
    outputName: String = sourceName.removeSuffix(".comp") + ".spv",
    defines: List<String> = emptyList(),
    withIncludes: Boolean = true,
): TaskProvider<Exec> = registerShader(taskName, sourceName, "compute", outputName, defines, withIncludes)

val waveSteps = listOf(
    "camera",
    "primary",
    "walk",
    "resolve",
    "specular_motion",
)

val productionShaderTasks = listOf(
    registerComputeShader("compileNeeAtPrepareShader", "nee_at_prepare.comp"),
    registerComputeShader("compileNeeAtTilesShader", "nee_at_tiles.comp"),
    registerComputeShader("compileNeeAtEnvironmentShader", "nee_at_environment.comp"),
    registerComputeShader("compileSharcUpdateShader", "sharc_update.comp"),
    registerComputeShader("compileSharcResolveShader", "sharc_resolve.comp"),
    registerComputeShader("compilePrimaryDepthShader", "primary_depth.comp"),
    registerComputeShader("compileSkyCacheShader", "sky_cache_build.comp"),
    registerComputeShader("compileExposureMeterShader", "exposure_meter.comp", withIncludes = false),
    registerComputeShader("compileTonemapShader", "tonemap.comp"),
    registerComputeShader("compileGpuPoseShader", "gpu_pose.comp"),
) + waveSteps.map { step ->
    registerComputeShader(
        taskName = "compilePath${step.replaceFirstChar(Char::uppercase)}Shader",
        sourceName = "path_$step.comp",
        outputName = "path_$step.spv",
    )
} + listOf(
    registerShader(
        taskName = "compilePathIndirectRayGenShader",
        sourceName = "path_indirect.comp",
        stage = "rgen",
        outputName = "path_indirect_rgen.spv",
        defines = listOf("LUMINA_RT_RAYGEN"),
    ),
    registerShader(
        taskName = "compilePathIndirectSerRayGenShader",
        sourceName = "path_indirect.comp",
        stage = "rgen",
        outputName = "path_indirect_ser_rgen.spv",
        defines = listOf("LUMINA_RT_RAYGEN", "LUMINA_RT_SER"),
    ),
    registerShader(
        taskName = "compilePathReflectionRayGenShader",
        sourceName = "path_reflection.comp",
        stage = "rgen",
        outputName = "path_reflection_rgen.spv",
        defines = listOf("LUMINA_RT_RAYGEN"),
    ),
    registerShader(
        taskName = "compilePathReflectionSerRayGenShader",
        sourceName = "path_reflection.comp",
        stage = "rgen",
        outputName = "path_reflection_ser_rgen.spv",
        defines = listOf("LUMINA_RT_RAYGEN", "LUMINA_RT_SER"),
    ),
    registerShader(
        taskName = "compilePathReflectionGuideRayGenShader",
        sourceName = "path_reflection_guide.comp",
        stage = "rgen",
        outputName = "path_reflection_guide_rgen.spv",
        defines = listOf("LUMINA_RT_RAYGEN"),
    ),
)

val compileLazyOnDemandBlasTestShader = tasks.register<Exec>("compileLazyOnDemandBlasTestShader") {
    val input = layout.projectDirectory.file("src/test/shaders/lazy_on_demand_blas.comp").asFile
    val output = layout.buildDirectory.file("lazy_on_demand_blas_test.spv")
    inputs.files(input, shaderIncludes)
    outputs.file(output)
    commandLine(
        resolveGlslc(),
        "--target-env=vulkan1.2",
        "--target-spv=spv1.5",
        "-O",
        "-I",
        shaderDir.asFile,
        input,
        "-o",
        output.get().asFile,
    )
}

tasks.named<Copy>("processResources") {
    from(productionShaderTasks) {
        into("assets/lumina/shaders")
    }
}

tasks.named<Copy>("processTestResources") {
    from(compileLazyOnDemandBlasTestShader)
}
