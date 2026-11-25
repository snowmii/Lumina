import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

val devModsDir = layout.projectDirectory.dir("run/mods").asFile
val devModsListFile = layout.projectDirectory.file("run/dev-mods.txt").asFile
val defaultMcVersion = providers.gradleProperty("minecraft_version").get()
val modrinthApi = "https://api.modrinth.com/v2"
val modrinthUserAgent = "Lumina-DevMods/1.0 (https://github.com/snowmii/Lumina)"
val bundledProjectIds = setOf("P7dR8mSH", "Ha28R6CL")
val bundledModIds = setOf("fabric-api", "fabric", "fabric-language-kotlin", "fabricloader", "minecraft", "java")

if (devModsListFile.isFile) {
    devModsListFile.readLines(StandardCharsets.UTF_8)
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .forEach { coord ->
            dependencies.add("localRuntime", coord) {
                (this as? ExternalModuleDependency)?.isTransitive = false
            }
        }
}

data class InstalledMod(
    val file: File,
    val id: String,
    val name: String,
    val version: String,
    val enabled: Boolean,
)

fun readInstalledMod(jarFile: File): InstalledMod {
    val enabled = jarFile.name.endsWith(".jar")
    val fallbackId = jarFile.name.removeSuffix(".disabled").removeSuffix(".jar")
    val metadata = runCatching {
        ZipFile(jarFile).use { zip ->
            val entry = zip.getEntry("fabric.mod.json") ?: return@use null
            zip.getInputStream(entry).use { stream ->
                @Suppress("UNCHECKED_CAST")
                JsonSlurper().parse(stream, "UTF-8") as? Map<String, Any?>
            }
        }
    }.getOrNull()
    return InstalledMod(
        file = jarFile,
        id = metadata?.get("id")?.toString() ?: fallbackId,
        name = metadata?.get("name")?.toString() ?: fallbackId,
        version = metadata?.get("version")?.toString() ?: "?",
        enabled = enabled,
    )
}

fun listInstalledMods(): List<InstalledMod> {
    if (!devModsDir.isDirectory) return emptyList()
    return devModsDir.listFiles { f -> f.isFile && (f.name.endsWith(".jar") || f.name.endsWith(".jar.disabled")) }
        ?.map(::readInstalledMod)
        ?.sortedBy { it.id.lowercase() }
        ?: emptyList()
}

fun findMatchingMods(query: String): List<InstalledMod> {
    val installed = listInstalledMods()
    if (query.equals("all", ignoreCase = true)) return installed
    val exact = installed.filter { it.id.equals(query, ignoreCase = true) || it.file.name.equals(query, ignoreCase = true) }
    if (exact.isNotEmpty()) return exact
    val q = query.lowercase()
    return installed.filter {
        it.id.lowercase().contains(q) ||
            it.name.lowercase().contains(q) ||
            it.file.name.lowercase().contains(q)
    }
}

fun sha1Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-1")
    file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun modrinthClient(): HttpClient = HttpClient.newBuilder()
    .followRedirects(HttpClient.Redirect.NORMAL)
    .build()

fun modrinthGetJson(client: HttpClient, url: String): Any? {
    val request = HttpRequest.newBuilder(URI.create(url))
        .header("User-Agent", modrinthUserAgent)
        .GET()
        .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    if (response.statusCode() == 404) return null
    check(response.statusCode() in 200..299) { "Modrinth API error ${response.statusCode()} for $url: ${response.body()}" }
    return JsonSlurper().parseText(response.body())
}

fun modrinthPostJson(client: HttpClient, url: String, payload: Any): Any {
    val request = HttpRequest.newBuilder(URI.create(url))
        .header("User-Agent", modrinthUserAgent)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JsonOutput.toJson(payload), StandardCharsets.UTF_8))
        .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
    check(response.statusCode() in 200..299) { "Modrinth API error ${response.statusCode()} for $url: ${response.body()}" }
    return JsonSlurper().parseText(response.body())
}

fun downloadFile(client: HttpClient, url: String, destination: File) {
    val request = HttpRequest.newBuilder(URI.create(url))
        .header("User-Agent", modrinthUserAgent)
        .GET()
        .build()
    val temp = File(destination.parentFile, "${destination.name}.part")
    val response = client.send(request, HttpResponse.BodyHandlers.ofFile(temp.toPath()))
    check(response.statusCode() in 200..299) { "Download failed (${response.statusCode()}) for $url" }
    Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
}

@Suppress("UNCHECKED_CAST")
fun selectPrimaryFile(versionObj: Map<String, Any?>): Map<String, Any?> {
    val files = versionObj["files"] as? List<Map<String, Any?>> ?: emptyList()
    return files.firstOrNull { it["primary"] == true }
        ?: files.firstOrNull { it["filename"]?.toString()?.endsWith(".jar") == true }
        ?: error("No downloadable jar found for Modrinth version ${versionObj["id"]}")
}

fun normalizeModrinthSpec(raw: String): Pair<String, String?> {
    val trimmed = raw.trim()
    val urlRegex = Regex("""https?://modrinth\.com/(?:mod|plugin|project)/([^/?#]+)(?:/version/([^/?#]+))?""")
    urlRegex.find(trimmed)?.let { match ->
        return match.groupValues[1] to match.groupValues[2].takeIf(String::isNotEmpty)
    }
    val colon = trimmed.indexOf(':')
    return if (colon > 0) {
        trimmed.substring(0, colon) to trimmed.substring(colon + 1).takeIf(String::isNotBlank)
    } else {
        trimmed to null
    }
}

fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

@Suppress("UNCHECKED_CAST")
fun installModrinthMod(
    client: HttpClient,
    projectOrSlug: String,
    requestedVersion: String?,
    mcVersion: String,
    includeDeps: Boolean,
    visited: MutableSet<String>,
    logger: Logger,
) {
    if (projectOrSlug in bundledProjectIds || projectOrSlug.lowercase() in bundledModIds) return
    val key = "${projectOrSlug.lowercase()}:${requestedVersion.orEmpty()}"
    if (!visited.add(key)) return

    val loadersParam = urlEncode("""["fabric"]""")
    val gameVersionsParam = urlEncode("""["$mcVersion"]""")
    val versionsUrl = if (requestedVersion == null) {
        "$modrinthApi/project/${urlEncode(projectOrSlug)}/version?loaders=$loadersParam&game_versions=$gameVersionsParam"
    } else {
        "$modrinthApi/project/${urlEncode(projectOrSlug)}/version?loaders=$loadersParam"
    }

    val versions = modrinthGetJson(client, versionsUrl) as? List<Map<String, Any?>>
        ?: error("Modrinth project '$projectOrSlug' not found.")

    val chosen = if (requestedVersion != null) {
        versions.firstOrNull {
            it["version_number"]?.toString().equals(requestedVersion, ignoreCase = true) ||
                it["id"]?.toString().equals(requestedVersion, ignoreCase = true)
        } ?: error("Version '$requestedVersion' not found for Fabric mod '$projectOrSlug'.")
    } else {
        versions.firstOrNull() ?: run {
            val allFabric = (modrinthGetJson(
                client,
                "$modrinthApi/project/${urlEncode(projectOrSlug)}/version?loaders=$loadersParam",
            ) as? List<Map<String, Any?>>).orEmpty()
            val availableMc = allFabric
                .flatMap { (it["game_versions"] as? List<String>).orEmpty() }
                .distinct()
                .take(8)
                .joinToString(", ")
            error(
                "No Fabric release of '$projectOrSlug' for Minecraft $mcVersion." +
                    if (availableMc.isNotEmpty()) " Available MC versions: $availableMc (override with -Pmc=<ver>)." else "",
            )
        }
    }

    val primaryFile = selectPrimaryFile(chosen)
    val filename = primaryFile["filename"].toString()
    val downloadUrl = primaryFile["url"].toString()
    devModsDir.mkdirs()

    val tempJar = File(devModsDir, ".$filename.tmp")
    downloadFile(client, downloadUrl, tempJar)
    val downloadedMeta = readInstalledMod(tempJar)

    if (downloadedMeta.id in bundledModIds) {
        tempJar.delete()
        return
    }

    listInstalledMods()
        .filter { it.id == downloadedMeta.id && it.file.name != filename }
        .forEach { old ->
            old.file.delete()
            logger.lifecycle("Replaced older {} ({})", old.file.name, old.version)
        }

    val targetFile = File(devModsDir, filename)
    Files.move(tempJar.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    logger.lifecycle("Installed {} {} -> run/mods/{}", downloadedMeta.id, downloadedMeta.version, filename)

    if (includeDeps) {
        val deps = (chosen["dependencies"] as? List<Map<String, Any?>>).orEmpty()
        for (dep in deps) {
            if (dep["dependency_type"]?.toString() != "required") continue
            val depProjectId = dep["project_id"]?.toString() ?: continue
            val depVersionId = dep["version_id"]?.toString()
            installModrinthMod(client, depProjectId, depVersionId, mcVersion, true, visited, logger)
        }
    }
}

tasks.register("devModAdd") {
    group = "dev mods"
    description = "Installs one or more Modrinth mods or local jars into run/mods (-Pmod=slug[,slug2] [-Pmc=26.3] [-Pdeps=true])"
    doLast {
        val rawSpecs = providers.gradleProperty("mod").orNull?.takeIf(String::isNotBlank)
            ?: error("Specify -Pmod=<slug|slug:version|modrinth-url|path/to.jar> (comma-separated for multiple)")
        val mcVersion = providers.gradleProperty("mc").getOrElse(defaultMcVersion)
        val includeDeps = providers.gradleProperty("deps").map(String::toBoolean).getOrElse(true)
        val client = modrinthClient()
        val visited = mutableSetOf<String>()

        for (spec in rawSpecs.split(',').map(String::trim).filter(String::isNotEmpty)) {
            val localFile = File(spec)
            if (localFile.isFile && localFile.name.endsWith(".jar")) {
                devModsDir.mkdirs()
                val target = File(devModsDir, localFile.name)
                Files.copy(localFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                val info = readInstalledMod(target)
                logger.lifecycle("Copied local mod {} {} -> run/mods/{}", info.id, info.version, target.name)
            } else {
                val (slug, requestedVersion) = normalizeModrinthSpec(spec)
                installModrinthMod(client, slug, requestedVersion, mcVersion, includeDeps, visited, logger)
            }
        }
    }
}

tasks.register("devModList") {
    group = "dev mods"
    description = "Lists mods currently installed in run/mods"
    doLast {
        val mods = listInstalledMods()
        if (mods.isEmpty()) {
            logger.lifecycle("No dev mods installed in run/mods/. Add one with: ./gradlew devModAdd -Pmod=<modrinth-slug>")
            return@doLast
        }
        logger.lifecycle("Dev mods in run/mods/ ({}):", mods.size)
        for (mod in mods) {
            val status = if (mod.enabled) "ON " else "OFF"
            logger.lifecycle("  [{}] {} ({}) v{}  —  {}", status, mod.id, mod.name, mod.version, mod.file.name)
        }
    }
}

tasks.register("devModToggle") {
    group = "dev mods"
    description = "Enables or disables dev mods in run/mods (-Pmod=<id|name|all> [-Penable=true|false])"
    doLast {
        val raw = providers.gradleProperty("mod").orNull?.takeIf(String::isNotBlank)
            ?: error("Specify -Pmod=<id|filename|all> (comma-separated for multiple)")
        val forcedState = providers.gradleProperty("enable").orNull?.toBooleanStrictOrNull()

        for (query in raw.split(',').map(String::trim).filter(String::isNotEmpty)) {
            val matches = findMatchingMods(query)
            if (matches.isEmpty()) {
                logger.warn("No dev mod matching '{}' in run/mods/", query)
                continue
            }
            for (mod in matches) {
                val targetEnabled = forcedState ?: !mod.enabled
                if (targetEnabled == mod.enabled) continue
                val newName = if (targetEnabled) mod.file.name.removeSuffix(".disabled") else "${mod.file.name}.disabled"
                val target = File(mod.file.parentFile, newName)
                Files.move(mod.file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                logger.lifecycle("{} {} ({})", if (targetEnabled) "Enabled" else "Disabled", mod.id, newName)
            }
        }
    }
}

tasks.register("devModRemove") {
    group = "dev mods"
    description = "Removes dev mods from run/mods (-Pmod=<id|name|all>)"
    doLast {
        val raw = providers.gradleProperty("mod").orNull?.takeIf(String::isNotBlank)
            ?: error("Specify -Pmod=<id|filename|all> (comma-separated for multiple)")

        for (query in raw.split(',').map(String::trim).filter(String::isNotEmpty)) {
            val matches = findMatchingMods(query)
            if (matches.isEmpty()) {
                logger.warn("No dev mod matching '{}' in run/mods/", query)
                continue
            }
            for (mod in matches) {
                if (mod.file.delete()) {
                    logger.lifecycle("Removed {} ({})", mod.id, mod.file.name)
                }
            }
        }
    }
}

tasks.register("devModUpdate") {
    group = "dev mods"
    description = "Updates Modrinth mods in run/mods to the latest compatible release for minecraft_version"
    doLast {
        val mods = listInstalledMods()
        if (mods.isEmpty()) {
            logger.lifecycle("No dev mods installed in run/mods/.")
            return@doLast
        }
        val mcVersion = providers.gradleProperty("mc").getOrElse(defaultMcVersion)
        val client = modrinthClient()
        val byHash = mods.associateBy { sha1Hex(it.file) }

        val payload = mapOf(
            "hashes" to byHash.keys.toList(),
            "algorithm" to "sha1",
            "loaders" to listOf("fabric"),
            "game_versions" to listOf(mcVersion),
        )
        @Suppress("UNCHECKED_CAST")
        val updates = modrinthPostJson(client, "$modrinthApi/version_files/update", payload) as Map<String, Map<String, Any?>>

        var updatedCount = 0
        for ((oldHash, mod) in byHash) {
            val latest = updates[oldHash] ?: continue
            val primaryFile = selectPrimaryFile(latest)
            @Suppress("UNCHECKED_CAST")
            val newHash = (primaryFile["hashes"] as? Map<String, Any?>)?.get("sha1")?.toString()
            if (newHash.equals(oldHash, ignoreCase = true)) continue

            val newFilename = primaryFile["filename"].toString() + if (mod.enabled) "" else ".disabled"
            val target = File(devModsDir, newFilename)
            downloadFile(client, primaryFile["url"].toString(), target)
            if (mod.file.absolutePath != target.absolutePath) mod.file.delete()
            logger.lifecycle("Updated {} -> {} (run/mods/{})", mod.id, latest["version_number"], newFilename)
            updatedCount++
        }
        if (updatedCount == 0) {
            logger.lifecycle("All Modrinth dev mods in run/mods/ are up to date for Minecraft {}.", mcVersion)
        }
    }
}
