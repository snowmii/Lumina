import java.io.File

val shaderDir = layout.projectDirectory.dir("src/main/resources/assets/lumina/shaders")
val shaderOutputDir = layout.buildDirectory.dir("generated/shaders/assets/lumina/shaders")
val shaderIncludeDir = shaderDir.dir("include")
val shaderIncludes = fileTree(shaderIncludeDir) { include("**/*.glsl") }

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
    input: File,
    output: Provider<RegularFile>,
    stage: String = "compute",
    defines: List<String> = emptyList(),
): TaskProvider<Exec> = tasks.register<Exec>(taskName) {
    inputs.file(input)
    inputs.files(shaderIncludes)
    inputs.property("stage", stage)
    inputs.property("defines", defines.joinToString(","))
    outputs.file(output)
    doFirst { output.get().asFile.parentFile.mkdirs() }
    commandLine(buildList {
        add(resolveGlslc().path)
        add("--target-env=vulkan1.2")
        add("--target-spv=spv1.5")
        add("-O")
        add("-fshader-stage=$stage")
        add("-I")
        add(shaderIncludeDir.asFile.path)
        defines.forEach { add("-D$it") }
        add(input.path)
        add("-o")
        add(output.get().asFile.path)
    })
}

fun registerPass(
    taskName: String,
    sourceName: String,
    outputName: String = sourceName.substringBeforeLast('.') + ".spv",
    stage: String = "compute",
    defines: List<String> = emptyList(),
) = registerShader(taskName, shaderDir.file(sourceName).asFile, shaderOutputDir.map { it.file(outputName) }, stage, defines)

fun registerTestShader(name: String) = registerShader(
    "compile" + name.split('_').joinToString("") { it.replaceFirstChar(Char::uppercase) } + "Shader",
    layout.projectDirectory.file("src/test/shaders/$name.comp").asFile,
    layout.buildDirectory.file("$name.spv"),
)

val productionShaderTasks = listOf(
    registerPass("compilePathCameraShader", "path_camera.comp"),
    registerPass("compilePathPrimaryShader", "path_primary.comp"),
    registerPass("compilePathShadowShader", "path_shadow.comp"),
    registerPass("compilePathBounceNeeShader", "path_bounce_nee.comp"),
    registerPass("compilePathResolveShader", "path_resolve.comp"),
    registerPass("compileWorldGridResolveShader", "world_grid_resolve.comp"),
    registerPass("compileIrradianceCacheUpdateShader", "irradiance_cache_update.comp"),
    registerPass("compileSpecularMotionShader", "path_specular_motion.comp"),
    registerPass("compileNeeAtPrepareShader", "nee_at_prepare.comp"),
    registerPass("compileSkyCacheShader", "sky_cache_build.comp"),
    registerPass("compileExposureMeterShader", "exposure_meter.comp"),
    registerPass("compileTonemapShader", "tonemap.comp"),
    registerPass("compileTonemapHdrShader", "tonemap.comp", "tonemap_hdr.spv", defines = listOf("TONEMAP_HDR_OUTPUT")),
    registerPass("compilePresentEncodeShader", "present_encode.comp"),
    registerPass("compilePresentEncodePq10Shader", "present_encode.comp", "present_encode_pq10.spv", defines = listOf("PRESENT_DST_PQ10")),
    registerPass("compileBloomShader", "bloom.comp"),
    registerPass("compileWaterWavesShader", "water_waves.comp"),
    registerPass("compileGpuPoseShader", "gpu_pose.comp"),
    registerPass("compileTlasInstancesShader", "tlas_instances.comp"),
    registerPass("compilePathBounceRayGenShader", "path_bounce.rgen", "path_bounce_rgen.spv", stage = "rgen"),
    registerPass("compilePathBounceTailRayGenShader", "path_bounce_tail.rgen", "path_bounce_tail_rgen.spv", stage = "rgen"),
    registerPass(
        "compilePathBounceSerRayGenShader", "path_bounce.rgen", "path_bounce_ser_rgen.spv",
        stage = "rgen", defines = listOf("LUMINA_SER"),
    ),
    registerPass(
        "compilePathBounceProfileRayGenShader", "path_bounce.rgen", "path_bounce_profile_rgen.spv",
        stage = "rgen", defines = listOf("LUMINA_PROFILE_BOUNCE"),
    ),
    registerPass(
        "compilePathBounceProfileSerRayGenShader", "path_bounce.rgen", "path_bounce_profile_ser_rgen.spv",
        stage = "rgen", defines = listOf("LUMINA_SER", "LUMINA_PROFILE_BOUNCE"),
    ),
)

val testShaderTasks = listOf("relief_march_test", "dielectric_math_test", "bsdf_sampling_test", "hdr_tonemap_test", "light_sampling_test", "irradiance_cache_test", "opacity_micromap_test").map(::registerTestShader)

tasks.named<Copy>("processResources") {
    from(productionShaderTasks) {
        into("assets/lumina/shaders")
    }
}

tasks.named<Copy>("processTestResources") {
    from(testShaderTasks)
}
