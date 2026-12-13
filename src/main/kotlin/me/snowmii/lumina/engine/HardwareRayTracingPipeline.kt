package me.snowmii.lumina.engine

import me.snowmii.lumina.engine.gi.BOUNCE_NEE_MODE
import me.snowmii.lumina.engine.gi.BounceStepTiming
import me.snowmii.lumina.engine.gi.MULTI_SAMPLE_MODE
import me.snowmii.lumina.engine.gi.NEE_AT_MODE
import me.snowmii.lumina.vk.pipeline.RayGenPipeline
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.pipeline.ShaderModule
import me.snowmii.lumina.vk.pipeline.readShader
import org.lwjgl.vulkan.VkCommandBuffer
import java.util.concurrent.ConcurrentHashMap

/** The bounce ray-generation shader, one pipeline per specialization. */
internal class HardwareRayTracingPipeline(
    private val context: VulkanContext,
    private val bindingSource: HardwareComputePipeline,
    textureArray: TracerTextureArray,
) : SpirvShader, AutoCloseable {
    val serActive: Boolean =
        context.invocationReorderEnabled &&
            System.getProperty("lumina.ser", "true") != "false" &&
            System.getenv("LUMINA_SER") != "0"
    override val shaderResource: String = selectShaderResource(serActive)
    private val compiledPipelines = ConcurrentHashMap<Int, RayGenPipeline.Program>()
    private val rayGenPipeline = RayGenPipeline(
        context, bindingSource.presentBindings, bindingSource.bindingTypes, textureArray.layout,
    )
    private var module: ShaderModule = try {
        ShaderModule(context, readShader(shaderResource))
    } catch (failure: Throwable) {
        rayGenPipeline.close()
        throw failure
    }
    internal val maxDispatchWidth: Long get() = rayGenPipeline.maxDispatchWidth
    private var lastBoundCommandBuffer = 0L
    private var lastBindingsVersion = -1L

    fun isCompiled(spec: Int): Boolean = compiledPipelines.containsKey(spec and SPEC_MASK)

    /** Thread-safe: concurrent callers for one spec wait for a single build. */
    fun compile(spec: Int) {
        compiledFor(spec)
    }

    override fun reloadSpirv(bytes: ByteArray) {
        val replacement = ShaderModule(context, bytes)
        val specs = compiledPipelines.keys.toList()
        val rebuilt = HashMap<Int, RayGenPipeline.Program>(specs.size)
        try {
            for (spec in specs) rebuilt[spec] = rayGenPipeline.build(replacement, spec)
        } catch (failure: Throwable) {
            rebuilt.values.forEach(RayGenPipeline.Program::close)
            replacement.close()
            throw failure
        }
        val previousModule = module
        module = replacement
        val retiredPipelines = specs.mapNotNull { compiledPipelines.remove(it) }
        compiledPipelines.putAll(rebuilt)
        context.retire(context.lastSubmittedToken()) {
            retiredPipelines.forEach(RayGenPipeline.Program::close)
            previousModule.close()
        }
    }

    fun traceIndirect(commandBuffer: VkCommandBuffer, spec: Int, indirectDeviceAddress: Long, phase: Int) {
        val compiled = compiledFor(spec)
        bindDescriptors(commandBuffer)
        rayGenPipeline.traceIndirect(commandBuffer, compiled, indirectDeviceAddress, phase)
    }

    private fun bindDescriptors(commandBuffer: VkCommandBuffer) {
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
    }

    private fun compiledFor(spec: Int): RayGenPipeline.Program =
        compiledPipelines.computeIfAbsent(spec and SPEC_MASK) { rayGenPipeline.build(module, it) }

    override fun close() {
        compiledPipelines.values.forEach(RayGenPipeline.Program::close)
        compiledPipelines.clear()
        module.close()
        rayGenPipeline.close()
    }

    companion object {
        private fun selectShaderResource(serEnabled: Boolean): String = when {
            BounceStepTiming.enabled && serEnabled -> "assets/lumina/shaders/path_bounce_profile_ser_rgen.spv"
            BounceStepTiming.enabled -> "assets/lumina/shaders/path_bounce_profile_rgen.spv"
            serEnabled -> "assets/lumina/shaders/path_bounce_ser_rgen.spv"
            else -> "assets/lumina/shaders/path_bounce_rgen.spv"
        }

        private const val SPEC_MASK = NEE_AT_MODE or BOUNCE_NEE_MODE or MULTI_SAMPLE_MODE
    }
}
