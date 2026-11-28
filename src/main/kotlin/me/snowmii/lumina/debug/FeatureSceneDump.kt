package me.snowmii.lumina.debug

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.FeatureBlas
import me.snowmii.lumina.engine.accel.FeatureScene
import me.snowmii.lumina.engine.accel.FeatureTail
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState
import net.minecraft.core.SectionPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.decoration.painting.Painting
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.EntityHitResult
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object FeatureSceneDump {
    private val logger = LoggerFactory.getLogger("lumina-scene-dump")
    private val timestampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)

    fun write(
        mc: Minecraft,
        features: FeatureScene,
        terrain: TerrainSections,
        capture: FeatureCapture.Frame?,
        textures: TracerTextureArray?,
    ): Path? {
        val level = mc.level ?: return null
        val logsDir = mc.gameDirectory.toPath().resolve("logs")
        Files.createDirectories(logsDir)
        val file = logsDir.resolve("lumina-scene-dump-${LocalDateTime.now().format(timestampFormat)}.txt")
        val camera = mc.gameRenderer.mainCamera()
        val camPos = camera.position()
        val forward = camera.forwardVector()
        val tail = TerrainAccel.featureTailDebug()
        val publishedStatic = tail?.staticOwners ?: emptySet()
        val out = StringBuilder()

        out.appendLine("=== Lumina Scene Dump ===")
        out.appendLine(String.format(
            Locale.ROOT,
            "time=%s dimension=%s camera=(%.3f, %.3f, %.3f) forward=(%.3f, %.3f, %.3f)",
            LocalDateTime.now(), level.dimension().identifier(),
            camPos.x, camPos.y, camPos.z, forward.x(), forward.y(), forward.z(),
        ))
        out.appendLine(
            "config: enabled=${LuminaConfig.enabled} skipsWorldRaster=${Lumina.skipsWorldRaster()} " +
                "floatingTextMode=${LuminaConfig.floatingTextMode} subsurface=${LuminaConfig.subsurface} " +
                "megakernel=${HardwarePathTracer.megakernel}",
        )
        out.appendLine("crosshair: ${describeHitResult(mc)}")
        out.appendLine(
            "textures: used=${textures?.usedCount ?: HardwarePathTracer.textureUsed()} " +
                "capacity=${textures?.capacity ?: HardwarePathTracer.textureCapacity()}",
        )
        out.appendLine("featureTail: ${describeTail(tail)}")
        val stats = features.stats
        out.appendLine(
            "featureStats: entTracked=${stats.entTracked} entExtracted=${stats.entExtracted} " +
                "entStatic=${stats.entStatic} entCaptured=${stats.entCaptured} entChanged=${stats.entChanged} " +
                "entUnsettleable=${stats.entUnsettleable} beTracked=${stats.beTracked} beVisible=${stats.beVisible} " +
                "beStatic=${stats.beStatic} staticOwners=${stats.staticOwners} changingOwners=${stats.changingOwners} " +
                "particleTris=${stats.particleTris}",
        )
        out.appendLine("streams: ${features.describeStreams()}")
        out.appendLine()

        val allEntities = level.entitiesForRendering().map { entity ->
            val dx = entity.x - camPos.x
            val dy = entity.y - camPos.y
            val dz = entity.z - camPos.z
            val distSq = dx * dx + dy * dy + dz * dz
            Triple(entity, distSq, dx * forward.x() + dy * forward.y() + dz * forward.z())
        }.sortedBy { it.second }

        out.appendLine("=== Entities (${allEntities.size}) ===")
        for ((entity, distSq, dot) in allEntities) {
            val pos = entity.blockPosition()
            val cx = SectionPos.blockToSectionCoord(pos.x)
            val cy = SectionPos.blockToSectionCoord(pos.y)
            val cz = SectionPos.blockToSectionCoord(pos.z)
            val hasChunk = level.chunkSource.hasChunk(cx, cz)
            val sectionTraceable = terrain.isSectionTraceable(level, pos)
            val shouldRenderDist = entity.shouldRender(camPos.x, camPos.y, camPos.z)
            val state = capture?.state(entity)
            val keptSettled = capture?.isKeptSettled(entity) == true
            val ownerInfo = features.describeEntity(entity, publishedStatic)
            val typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.type)
            out.append(String.format(
                Locale.ROOT,
                "id=%d type=%s class=%s pos=(%.2f,%.2f,%.2f) block=(%d,%d,%d) sec=(%d,%d,%d) dist=%.2f dot=%.2f " +
                    "removed=%b invis=%b chunk=%b traceable=%b distOk=%b kept=%b state=%s | %s",
                entity.id, typeId, entity.javaClass.simpleName,
                entity.x, entity.y, entity.z, pos.x, pos.y, pos.z, cx, cy, cz,
                kotlin.math.sqrt(distSq), dot,
                entity.isRemoved, entity.isInvisible, hasChunk, sectionTraceable, shouldRenderDist,
                keptSettled, state?.javaClass?.simpleName ?: "null", ownerInfo,
            ))
            appendEntityDetails(out, mc, entity, state, textures)
            out.appendLine()
        }

        val blockOwners = features.describeBlockEntities(camPos, capture)
        out.appendLine()
        out.appendLine("=== Tracked BlockEntities (${blockOwners.size}) ===")
        for (line in blockOwners) out.appendLine(line)

        Files.writeString(file, out.toString())
        logger.info("Wrote Lumina scene dump to {}", file.toAbsolutePath())
        mc.gui.hud.chat.addClientSystemMessage(
            Component.literal("[Lumina] Saved scene dump: logs/${file.fileName} (${allEntities.size} entities)"),
        )
        return file
    }

    private fun describeHitResult(mc: Minecraft): String = when (val hit = mc.hitResult) {
        null -> "null"
        is EntityHitResult -> {
            val e = hit.entity
            "ENTITY id=${e.id} type=${BuiltInRegistries.ENTITY_TYPE.getKey(e.type)} class=${e.javaClass.simpleName} " +
                "pos=(${String.format(Locale.ROOT, "%.2f,%.2f,%.2f", e.x, e.y, e.z)})"
        }
        is BlockHitResult -> {
            val state = mc.level?.getBlockState(hit.blockPos)
            "BLOCK pos=(${hit.blockPos.x},${hit.blockPos.y},${hit.blockPos.z}) face=${hit.direction} state=$state"
        }
        else -> hit.type.name
    }

    private fun describeTail(tail: FeatureTail?): String {
        if (tail == null) return "null"
        return "valid=${tail.valid} count=${tail.count} geomCount=${tail.geometryCount} " +
            "publishedStatic=${tail.staticOwners.size} staticRev=${tail.staticRevision} changingRev=${tail.changingRevision} " +
            "static=[${describeBlas(tail.static)}] changing=[${describeBlas(tail.changing)}] viewer=[${describeBlas(tail.viewer)}]"
    }

    private fun describeBlas(blas: FeatureBlas?): String {
        if (blas == null) return "none"
        val bounds = blas.debugBounds?.geometryBounds
        val boundsStr = if (bounds == null) "null" else String.format(
            Locale.ROOT, "(%.1f,%.1f,%.1f)..(%.1f,%.1f,%.1f)",
            bounds.minX, bounds.minY, bounds.minZ, bounds.maxX, bounds.maxY, bounds.maxZ,
        )
        return "valid=${blas.valid} tris=${blas.debugBounds?.triangleCount ?: 0} geoms=${blas.geometries.size} " +
            "origin=(${SectionPos.x(blas.origin)},${SectionPos.y(blas.origin)},${SectionPos.z(blas.origin)}) bounds=$boundsStr"
    }

    private fun appendEntityDetails(
        out: StringBuilder,
        mc: Minecraft,
        entity: Entity,
        state: Any?,
        textures: TracerTextureArray?,
    ) {
        if (entity.hasCustomName() || entity.shouldShowName()) {
            val label = (entity.customName?.string ?: entity.name.string).replace("\n", "\\n").replace("\r", "\\r")
            out.append(" name=\"$label\" showName=${entity.shouldShowName()}")
        }
        when (entity) {
            is ItemFrame -> {
                val item = entity.item
                val framedMapId = entity.getFramedMapId(item)
                val stateMapId = (state as? ItemFrameRenderState)?.mapId
                val mapData = framedMapId?.let { entity.level().getMapData(it) }
                val nonZeroColors = mapData?.colors?.count { it.toInt() != 0 } ?: -1
                val mapTexInfo = if (framedMapId != null) {
                    val loc = Identifier.withDefaultNamespace("map/${framedMapId.id()}")
                    val view = runCatching { mc.textureManager.getTexture(loc).textureView }.getOrNull()
                    val idx = if (view == null) -1 else textures?.indexOf(view) ?: HardwarePathTracer.textureIndexOf(view)
                    "texIdx=$idx closed=${view?.isClosed}"
                } else "texIdx=none"
                out.append(
                    " [ItemFrame dir=${entity.direction} rot=${entity.rotation} glow=${entity.type === EntityTypes.GLOW_ITEM_FRAME} " +
                        "item=${BuiltInRegistries.ITEM.getKey(item.item)}x${item.count} " +
                        "framedMap=${framedMapId?.id()} stateMap=${stateMapId?.id()} " +
                        "hasMapData=${mapData != null} nonZeroPx=$nonZeroColors $mapTexInfo]",
                )
            }
            is Painting -> {
                val variant = entity.variant.value()
                out.append(
                    " [Painting dir=${entity.direction} variant=${entity.variant.registeredName} " +
                        "size=${variant.width()}x${variant.height()}]",
                )
            }
            is Display -> {
                val rs = entity.renderState()
                val brightness = rs?.brightnessOverride() ?: -1
                val brightnessStr = if (brightness == -1) "none" else
                    "block=${LightCoordsUtil.block(brightness)},sky=${LightCoordsUtil.sky(brightness)}"
                out.append(" [Display billboard=${rs?.billboardConstraints()} brightness=$brightnessStr")
                when (entity) {
                    is Display.TextDisplay -> {
                        val text = entity.textRenderState()?.text()?.string?.replace("\n", "\\n")?.replace("\r", "\\r")
                        out.append(" text=\"$text\"")
                    }
                    is Display.ItemDisplay -> {
                        val stack = entity.itemStack
                        out.append(" item=${BuiltInRegistries.ITEM.getKey(stack.item)}x${stack.count}")
                    }
                    is Display.BlockDisplay -> out.append(" block=${entity.blockRenderState()?.blockState()}")
                }
                out.append("]")
            }
        }
    }
}
