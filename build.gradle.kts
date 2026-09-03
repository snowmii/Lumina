import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
	id("net.fabricmc.fabric-loom")
	id("org.jetbrains.kotlin.jvm") version "2.4.10"
}

dependencies {
	// To change the versions see the gradle.properties file
	minecraft("com.mojang:minecraft:${providers.gradleProperty("minecraft_version").get()}")
	implementation("net.fabricmc:fabric-loader:${providers.gradleProperty("loader_version").get()}")
	implementation("me.snowmii:vk-lib:${providers.gradleProperty("version").get()}")
	"localRuntime"("me.snowmii:vk-lib:${providers.gradleProperty("version").get()}") { isTransitive = false }
	"localRuntime"("net.litetex.mcm:dev-auth-neo:${providers.gradleProperty("dev_auth_neo_version").get()}")
	compileOnly("me.snowmii:mc-dlss:1.0.0")

	// Fabric API. This is technically optional, but you probably want it anyway.
	implementation("net.fabricmc.fabric-api:fabric-api:${providers.gradleProperty("fabric_api_version").get()}")
    implementation("net.fabricmc:fabric-language-kotlin:${providers.gradleProperty("fabric_kotlin_version").get()}")
    testImplementation(kotlin("test"))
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

val compileHwGiverShader = tasks.register<Exec>("compileHwGiverShader") {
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
	commandLine(resolveGlslc(), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwMaintenanceShader = tasks.register<Exec>("compileHwMaintenanceShader") {
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/maintain_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/maintain_gi_hw.spv")
	inputs.files(input, file("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl"))
	outputs.file(output)
	commandLine(resolveGlslc(), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwResolveShader = tasks.register<Exec>("compileHwResolveShader") {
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
	commandLine(resolveGlslc(), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwSunGiverShader = tasks.register<Exec>("compileHwSunGiverShader") {
	val shaderDir = file("src/main/resources/assets/lumina/shaders")
	val input = file("src/main/resources/assets/lumina/shaders/sun_giver_gi_hw.comp")
	val output = file("src/main/resources/assets/lumina/shaders/sun_giver_gi_hw.spv")
	inputs.files(
		input,
		file("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/bsdf.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/rt_query.glsl"),
		file("src/main/resources/assets/lumina/shaders/include/lumina_atlas_hit.glsl"),
	)
	outputs.file(output)
	commandLine(resolveGlslc(), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

val compileHwTakerShader = tasks.register<Exec>("compileHwTakerShader") {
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
	commandLine(resolveGlslc(), "--target-env=vulkan1.2", "--target-spv=spv1.4", "-O", "-fshader-stage=compute", "-I", shaderDir, input, "-o", output)
}

tasks.processResources {
	val version = version
	inputs.property("version", version)
	dependsOn(
		compileHwGiverShader,
		compileHwSunGiverShader,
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
	providers.gradleProperty("devauth.enabled").orNull?.let { systemProperty("devauth.enabled", it) }
	providers.gradleProperty("devauth.account").orNull?.let { systemProperty("devauth.account", it) }
	providers.gradleProperty("devauth.microsoft.oauth2.grant-flow").orNull?.let {
		systemProperty("devauth.microsoft.oauth2.grant-flow", it)
	}
	jvmArgs("--enable-native-access=ALL-UNNAMED")
	args("--graphicsBackend", "vulkan")
	args("--quickPlaySingleplayer", "ray-tracing-test-place")
	args("-DMC_DEBUG_ENABLED")
	args("-DMC_DEBUG_HOTKEYS")
	// Temporary device-loss probes; enable each independently with a Gradle property.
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
