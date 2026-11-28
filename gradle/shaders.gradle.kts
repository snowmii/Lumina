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

fun registerComputeShader(
    taskName: String,
    sourceName: String,
    outputName: String = sourceName.removeSuffix(".comp") + ".spv",
    defines: List<String> = emptyList(),
    withIncludes: Boolean = true,
): TaskProvider<Exec> = tasks.register<Exec>(taskName) {
    val input = shaderDir.file(sourceName).asFile
    val output = shaderOutputDir.map { it.file(outputName) }
    inputs.file(input)
    if (withIncludes) inputs.files(shaderIncludes)
    if (defines.isNotEmpty()) inputs.property("defines", defines.joinToString(","))
    outputs.file(output)
    doFirst { output.get().asFile.parentFile.mkdirs() }

    val argsList = buildList {
        add(resolveGlslc().path)
        add("--target-env=vulkan1.3")
        add("--target-spv=spv1.6")
        add("-O")
        add("-fshader-stage=compute")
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

val takerDefines = providers.gradleProperty("taker.defines").orNull.orEmpty()
    .split(',')
    .filter(String::isNotBlank)

val waveSteps = listOf(
    "camera",
    "primary",
    "walk",
    "reflection",
    "indirect",
    "resolve",
    "specular_motion",
)

val productionShaderTasks = listOf(
    registerComputeShader("compileHwTakerShader", "path_trace.comp", defines = takerDefines),
    registerComputeShader(
        "compileHwTakerProfileShader",
        "path_trace.comp",
        outputName = "path_trace_profile.spv",
        defines = listOf("LUMINA_PROFILE_TAKER=1"),
    ),
    registerComputeShader("compileNeeAtPrepareShader", "nee_at_prepare.comp"),
    registerComputeShader("compileNeeAtEnvironmentShader", "nee_at_environment.comp"),
    registerComputeShader("compileSharcResolveShader", "sharc_resolve.comp"),
    registerComputeShader("compilePrimaryDepthShader", "primary_depth.comp"),
    registerComputeShader("compileSkyCacheShader", "sky_cache_build.comp"),
    registerComputeShader("compileExposureMeterShader", "exposure_meter.comp", withIncludes = false),
    registerComputeShader("compileGpuPoseShader", "gpu_pose.comp"),
) + waveSteps.map { step ->
    registerComputeShader(
        taskName = "compilePath${step.replaceFirstChar(Char::uppercase)}Shader",
        sourceName = "path_$step.comp",
        outputName = "path_$step.spv",
    )
}

val compileLazyOnDemandBlasTestShader = tasks.register<Exec>("compileLazyOnDemandBlasTestShader") {
    val input = layout.projectDirectory.file("src/test/shaders/lazy_on_demand_blas.comp").asFile
    val output = layout.buildDirectory.file("lazy_on_demand_blas_test.spv")
    inputs.files(input, shaderIncludes)
    outputs.file(output)
    commandLine(
        resolveGlslc(),
        "--target-env=vulkan1.3",
        "--target-spv=spv1.6",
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
