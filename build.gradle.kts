import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
	id("net.fabricmc.fabric-loom")
	`maven-publish`
	id("org.jetbrains.kotlin.jvm") version "2.4.10"
}

repositories {
	// Add repositories to retrieve artifacts from in here.
	// You should only use this when depending on other mods because
	// Loom adds the essential maven repositories to download Minecraft and libraries from automatically.
	// See https://docs.gradle.org/current/userguide/declaring_repositories.html
	// for more information about repositories.
}


dependencies {
	// To change the versions see the gradle.properties file
	minecraft("com.mojang:minecraft:${providers.gradleProperty("minecraft_version").get()}")
	implementation("net.fabricmc:fabric-loader:${providers.gradleProperty("loader_version").get()}")
	implementation("me.snowmii:vk-lib:${providers.gradleProperty("version").get()}")
	"localRuntime"("me.snowmii:vk-lib:${providers.gradleProperty("version").get()}") { isTransitive = false }
	compileOnly("me.snowmii:mc-dlss:1.0.0")

	// Fabric API. This is technically optional, but you probably want it anyway.
	implementation("net.fabricmc.fabric-api:fabric-api:${providers.gradleProperty("fabric_api_version").get()}")
    implementation("net.fabricmc:fabric-language-kotlin:${providers.gradleProperty("fabric_kotlin_version").get()}")
    testImplementation(kotlin("test"))
}

val compileHwShaders = tasks.register<Exec>("compileHwShaders") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val glslc = file("$vulkanSdk/bin/glslc.exe")
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/sun_ray_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/sun_ray_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/sun_shade.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
	)
	outputs.file(output)
	commandLine(
		glslc,
		"--target-env=vulkan1.2",
		"--target-spv=spv1.4",
		"-fshader-stage=compute",
		"-I", shaderDir,
		input,
		"-o",
		output,
	)
}

val compileHwEmissiveShader = tasks.register<Exec>("compileHwEmissiveShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/emissive_ray_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/emissive_ray_hw.spv")
	inputs.files(input, file("src/main/resources/assets/lumina/shaders/include/sun_trace.glsl"), file("src/main/resources/assets/lumina/shaders/include/sun_shade.glsl"), file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"), file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"))
	outputs.file(output)
	commandLine(
		file("$vulkanSdk/bin/glslc.exe"),
		"--target-env=vulkan1.2",
		"--target-spv=spv1.4",
		"-fshader-stage=compute",
		"-I", shaderDir,
		input,
		"-o",
		output,
	)
}

val compileHwAmbientShader = tasks.register<Exec>("compileHwAmbientShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/ambient_ray_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/ambient_ray_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
	)
	outputs.file(output)
	commandLine(
		file("$vulkanSdk/bin/glslc.exe"),
		"--target-env=vulkan1.2",
		"--target-spv=spv1.4",
		"-fshader-stage=compute",
		"-I", shaderDir,
		input,
		"-o",
		output,
	)
}

val compileHwGiverShader = tasks.register<Exec>("compileHwGiverShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/giver_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/giver_gi_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/skylight.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
	)
	outputs.file(output)
	commandLine(file("$vulkanSdk/bin/glslc.exe"), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwSunVisibilityShader = tasks.register<Exec>("compileHwSunVisibilityShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/sun_visibility_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/sun_visibility_gi_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/sun_shade.glsl"),
	)
	outputs.file(output)
	commandLine(file("$vulkanSdk/bin/glslc.exe"), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwMaintenanceShader = tasks.register<Exec>("compileHwMaintenanceShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/maintain_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/maintain_gi_hw.spv")
	inputs.files(input, file("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl"))
	outputs.file(output)
	commandLine(file("$vulkanSdk/bin/glslc.exe"), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwResolveShader = tasks.register<Exec>("compileHwResolveShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/resolve_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/resolve_gi_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
	)
	outputs.file(output)
	commandLine(file("$vulkanSdk/bin/glslc.exe"), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwTakerShader = tasks.register<Exec>("compileHwTakerShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/taker_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/taker_gi_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/skylight.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
	)
	outputs.file(output)
	commandLine(file("$vulkanSdk/bin/glslc.exe"), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwDebugShader = tasks.register<Exec>("compileHwDebugShader") {
	val vulkanSdk = System.getenv("VULKAN_SDK") ?: "C:\\VulkanSDK\\1.4.357.0"
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/ray_debug_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/ray_debug_hw.spv")
	inputs.files(input, file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"), file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"))
	outputs.file(output)
	commandLine(file("$vulkanSdk/bin/glslc.exe"), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

tasks.processResources {
	val version = version
	inputs.property("version", version)
	dependsOn(
		compileHwShaders,
		compileHwEmissiveShader,
		compileHwAmbientShader,
		compileHwDebugShader,
		compileHwGiverShader,
		compileHwSunVisibilityShader,
		compileHwTakerShader,
		compileHwMaintenanceShader,
		compileHwResolveShader,
	)

	filesMatching("fabric.mod.json") {
		expand("version" to version)
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.release = 25
}

tasks.withType<JavaExec>().matching { it.name.startsWith("runClient") }.configureEach {
	val dlssData = file("../mc-dlss/build/dlss-data")
	dependsOn(gradle.includedBuild("mc-dlss").task(":streamline:provisionStreamlineSdk"))
	jvmArgs("--enable-native-access=ALL-UNNAMED")
	args("--graphicsBackend", "vulkan")
	args("--quickPlaySingleplayer", "ray-tracing-test-place")
	args("-DMC_DEBUG_ENABLED")
	args("-DMC_DEBUG_HOTKEYS")
	// Temporary device-loss probes; enable each independently with a Gradle property.
	if (providers.gradleProperty("disableHwGiDispatch").orNull == "true") {
		environment("LUMINA_DISABLE_HW_GI_DISPATCH", "1")
	}
	if (providers.gradleProperty("skipHwTlasBuild").orNull == "true") {
		environment("LUMINA_SKIP_HW_TLAS_BUILD", "1")
	}
	if (providers.gradleProperty("vkValidation").orNull == "true") {
		environment("VK_INSTANCE_LAYERS", "VK_LAYER_KHRONOS_validation")
		systemProperty("mc.dlss.disable-vulkan-proxies", "true")
	}
	systemProperty("mc.dlss.sdk-path", dlssData.absolutePath)
	systemProperty("mc.dlss.data-path", dlssData.absolutePath)
	for (name in listOf("enabled", "mode", "preset", "output-width", "output-height", "debug-log")) {
		providers.gradleProperty("mc.dlss.$name").orNull?.let { systemProperty("mc.dlss.$name", it) }
	}
}

kotlin {
	compilerOptions {
		jvmTarget = JvmTarget.JVM_25
	}
}

java {
	// Loom will automatically attach sourcesJar to a RemapSourcesJar task and to the "build" task
	// if it is present.
	// If you remove this line, sources will not be generated.
	withSourcesJar()

	sourceCompatibility = JavaVersion.VERSION_25
	targetCompatibility = JavaVersion.VERSION_25
}

tasks.named("sourcesJar") {
	dependsOn(
		compileHwShaders,
		compileHwEmissiveShader,
		compileHwAmbientShader,
		compileHwDebugShader,
		compileHwGiverShader,
		compileHwTakerShader,
		compileHwMaintenanceShader,
		compileHwResolveShader,
	)
}

tasks.jar {
	val projectName = project.name
	inputs.property("projectName", projectName)

	from("LICENSE") {
		rename { "${it}_$projectName" }
	}
}

// configure the maven publication
publishing {
	publications {
		register<MavenPublication>("mavenJava") {
			from(components["java"])
		}
	}

	// See https://docs.gradle.org/current/userguide/publishing_maven.html for information on how to set up publishing.
	repositories {
		// Add repositories to publish to here.
		// Notice: This block does NOT have the same function as the block in the top level.
		// The repositories here will be used for publishing your artifact, not for
		// retrieving dependencies.
	}
}
