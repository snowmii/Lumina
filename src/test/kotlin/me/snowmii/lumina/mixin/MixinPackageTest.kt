package me.snowmii.lumina.mixin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

class MixinPackageTest {
    @Test
    fun `every class in mixin package is listed in lumina mixins json`() {
        val mixinsJson = Path.of("src/main/resources/lumina.mixins.json")
        val root = Json.parseToJsonElement(Files.readString(mixinsJson)).jsonObject
        val pkg = root.getValue("package").jsonPrimitive.content
        val registered = buildSet {
            for (section in listOf("mixins", "client", "server")) {
                root[section]?.jsonArray?.forEach { add(it.jsonPrimitive.content) }
            }
        }

        val mixinDir = Path.of("src/main/java").resolve(pkg.replace('.', '/'))
        val stray = mutableListOf<String>()
        Files.walk(mixinDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".java") }
                .forEach { file ->
                    val rel = mixinDir.relativize(file).toString()
                        .replace('\\', '.')
                        .replace('/', '.')
                        .removeSuffix(".java")
                    if (rel !in registered) stray.add("$pkg.$rel")
                }
        }
        assertTrue(
            stray.isEmpty(),
            "Non-mixin classes inside $pkg cause Mixin IllegalClassLoadError at runtime: $stray",
        )
    }
}
