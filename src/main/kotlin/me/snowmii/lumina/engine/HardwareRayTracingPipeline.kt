package me.snowmii.lumina.engine

import me.snowmii.lumina.engine.gi.BOUNCE_NEE_MODE
import me.snowmii.lumina.engine.gi.MULTI_SAMPLE_MODE
import me.snowmii.lumina.engine.gi.NEE_AT_MODE
import me.snowmii.lumina.engine.gi.NO_BOUNCES_MODE
import me.snowmii.lumina.engine.gi.RR_GUIDES_MODE
import me.snowmii.lumina.engine.gi.SHARC_MODE
import me.snowmii.lumina.vk.pipeline.RayGenPipeline
import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.pipeline.ShaderModule
import me.snowmii.lumina.vk.pipeline.readShader
import org.lwjgl.vulkan.VkCommandBuffer
import java.util.concurrent.ConcurrentHashMap

internal class HardwareRayTracingPipeline(
    private val context: VulkanContext,
    private val bindingSource: HardwareRayPipeline,
    textureArray: TracerTextureArray,
) : AutoCloseable {
    enum class RayGen(val resource: String, val ser: Boolean, val specializationMask: Int) {
        INDIRECT("assets/lumina/shaders/path_indirect_rgen.spv", false, INDIRECT_SPEC_MASK),
        INDIRECT_SER("assets/lumina/shaders/path_indirect_ser_rgen.spv", true, INDIRECT_SPEC_MASK),
        REFLECTION("assets/lumina/shaders/path_reflection_rgen.spv", false, REFLECTION_SPEC_MASK),
        REFLECTION_SER("assets/lumina/shaders/path_reflection_ser_rgen.spv", true, REFLECTION_SPEC_MASK),
        REFLECTION_GUIDE("assets/lumina/shaders/path_reflection_guide_rgen.spv", false, 0),
    }

    val rayGenVariants: List<RayGen> = RayGen.entries.filter { !it.ser || context.rayTracingSerEnabled }

    private data class Key(val stage: RayGen, val specValue: Int)

    private val modules = HashMap<RayGen, ShaderModule>()
    private val compiledPipelines = ConcurrentHashMap<Key, RayGenPipeline.Program>()
    private val rayGenPipeline = RayGenPipeline(
        context, bindingSource.presentBindings, bindingSource.bindingTypes, textureArray.layout,
    )
    internal val maxDispatchWidth: Long get() = rayGenPipeline.maxDispatchWidth
    private var lastBoundCommandBuffer = 0L
    private var lastBindingsVersion = -1L

    init {
        try {
            rayGenVariants.forEach { stage ->
                modules[stage] = ShaderModule(context, readShader(stage.resource))
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun isCompiled(stage: RayGen, spec: Int): Boolean =
        stage !in modules || compiledPipelines.containsKey(Key(stage, spec and stage.specializationMask))

    /** Thread-safe: concurrent callers for one key wait for a single build. */
    fun compile(stage: RayGen, spec: Int) {
        compiledFor(stage, spec and stage.specializationMask)
    }

    fun reloadSpirv(stage: RayGen, bytes: ByteArray) {
        val module = ShaderModule(context, bytes)
        val keys = compiledPipelines.keys.filter { it.stage == stage }
        val rebuilt = HashMap<Key, RayGenPipeline.Program>(keys.size)
        val previousModule = modules.getValue(stage)
        modules[stage] = module
        try {
            for (key in keys) rebuilt[key] = buildPipeline(stage, key.specValue)
        } catch (failure: Throwable) {
            modules[stage] = previousModule
            rebuilt.values.forEach(RayGenPipeline.Program::close)
            module.close()
            throw failure
        }
        val retiredPipelines = keys.mapNotNull { compiledPipelines.remove(it) }
        compiledPipelines.putAll(rebuilt)
        context.retire(context.lastSubmittedToken()) {
            retiredPipelines.forEach(RayGenPipeline.Program::close)
            previousModule.close()
        }
    }

    fun traceIndirect(
        commandBuffer: VkCommandBuffer,
        stage: RayGen,
        specValue: Int,
        indirectDeviceAddress: Long,
        phase: Int,
    ) {
        val compiled = compiledFor(stage, specValue and stage.specializationMask)
        val cmdAddress = commandBuffer.address()
        val version = bindingSource.bindingsVersion
        if (lastBoundCommandBuffer != cmdAddress || lastBindingsVersion != version) {
            bindingSource.pushDescriptorsTo(
                commandBuffer,
                RayGenPipeline.BIND_POINT,
                rayGenPipeline.layout,
            )
            lastBoundCommandBuffer = cmdAddress
            lastBindingsVersion = version
        }
        rayGenPipeline.traceIndirect(commandBuffer, compiled, indirectDeviceAddress, phase)
    }

    private fun compiledFor(stage: RayGen, specValue: Int): RayGenPipeline.Program =
        compiledPipelines.computeIfAbsent(Key(stage, specValue)) { buildPipeline(stage, specValue) }

    private fun buildPipeline(stage: RayGen, specValue: Int): RayGenPipeline.Program =
        rayGenPipeline.build(modules.getValue(stage), specValue)

    override fun close() {
        compiledPipelines.values.forEach(RayGenPipeline.Program::close)
        compiledPipelines.clear()
        modules.values.forEach(ShaderModule::close)
        modules.clear()
        rayGenPipeline.close()
    }

    private companion object {
        const val INDIRECT_SPEC_MASK = NEE_AT_MODE or NO_BOUNCES_MODE or BOUNCE_NEE_MODE or SHARC_MODE
        const val REFLECTION_SPEC_MASK = INDIRECT_SPEC_MASK or RR_GUIDES_MODE or MULTI_SAMPLE_MODE
    }
}
