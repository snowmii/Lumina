package me.snowmii.lumina.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** CPU mirror of `include/bsdf.glsl` for math checks. */
object Bsdf {
    data class Surface(
        val diffuseAlbedo: Vec3,
        val specularF0: Vec3,
        val linearRoughness: Float,
        val diffuseWeight: Float,
    )

    data class Sample(
        val direction: Vec3,
        val f: Vec3,
        val pdf: Float,
        val specular: Boolean,
    )

    data class Vec3(val x: Float, val y: Float, val z: Float) {
        operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
        operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
        operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
        operator fun times(o: Vec3) = Vec3(x * o.x, y * o.y, z * o.z)
        fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
        fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
        fun length() = sqrt(dot(this))
        fun normalized(): Vec3 {
            val len = length()
            return if (len > 1e-8f) this * (1f / len) else Vec3(0f, 0f, 0f)
        }
        fun isFinite() = x.isFinite() && y.isFinite() && z.isFinite()
        fun luminance() = dot(Vec3(0.2126f, 0.7152f, 0.0722f))
    }

    fun translucentTransmittance(linearColor: Vec3, alpha: Float): Vec3 {
        val weight = sqrt(alpha.coerceIn(0f, 1f))
        return Vec3(1f, 1f, 1f) * (1f - weight) + linearColor * weight
    }

    private fun safeDiv(n: Float, d: Float) = n / max(d, 1e-8f)
    private fun clampRoughness(r: Float) = r.coerceIn(0.045f, 1f)

    fun schlickFresnel(f0: Vec3, cosTheta: Float): Vec3 {
        val m = (1f - cosTheta).coerceIn(0f, 1f)
        val m2 = m * m
        val m5 = m2 * m2 * m
        return f0 + (Vec3(1f, 1f, 1f) - f0) * m5
    }

    fun ggxD(nDotH: Float, alpha: Float): Float {
        val a2 = alpha * alpha
        val d = nDotH * nDotH * (a2 - 1f) + 1f
        return a2 / max(PI.toFloat() * d * d, 1e-12f)
    }

    fun smithG1(nDotX: Float, alpha: Float): Float {
        val n = nDotX.coerceIn(1e-8f, 1f)
        val a2 = alpha * alpha
        val tan2 = (1f - n * n) / (n * n)
        return 2f / (1f + sqrt(1f + a2 * tan2))
    }

    fun evaluate(material: Surface, normal: Vec3, outgoing: Vec3, incoming: Vec3): Vec3 {
        val nDotV = normal.dot(outgoing)
        val nDotL = normal.dot(incoming)
        if (nDotV <= 0f || nDotL <= 0f) return Vec3(0f, 0f, 0f)
        if (
            material.linearRoughness <= 1f / 255f &&
            material.diffuseAlbedo.luminance() * material.diffuseWeight <= 1e-8f
        ) {
            return Vec3(0f, 0f, 0f)
        }

        val weight = material.diffuseWeight.coerceIn(0f, 1f)
        if (material.specularF0.luminance() <= 1e-8f) {
            return material.diffuseAlbedo * (1f / PI.toFloat()) * weight
        }

        var h = outgoing + incoming
        if (h.dot(h) < 1e-12f) return Vec3(0f, 0f, 0f)
        h = h.normalized()

        val nDotH = max(normal.dot(h), 0f)
        val vDotH = max(outgoing.dot(h), 0f)
        val alpha = clampRoughness(material.linearRoughness)
        val f = schlickFresnel(material.specularF0, vDotH)
        val d = ggxD(nDotH, alpha)
        val g = smithG1(nDotL, alpha) * smithG1(nDotV, alpha)
        val specular = f * safeDiv(d * g, 4f * nDotV * nDotL)
        val diffuse = material.diffuseAlbedo * (1f / PI.toFloat()) * (Vec3(1f, 1f, 1f) - f) * weight
        return diffuse + specular
    }

    fun diffuseSpecularMix(material: Surface): Float {
        val diffWeight = material.diffuseWeight.coerceIn(0f, 1f) * material.diffuseAlbedo.luminance()
        val specWeight = material.specularF0.luminance()
        val sum = diffWeight + specWeight
        if (sum <= 1e-8f) return 1f
        return (diffWeight / sum).coerceIn(0f, 1f)
    }

    fun wangHash(seed: UInt): UInt {
        var s = seed
        s += s shl 10
        s = s xor (s shr 6)
        s += s shl 3
        s = s xor (s shr 11)
        s += s shl 15
        return s
    }

    fun nextFloat(seed: UIntArray): Float {
        seed[0] = wangHash(seed[0])
        return seed[0].toFloat() * (1f / 4294967296f)
    }

    private fun orthonormalBasis(n: Vec3): Pair<Vec3, Vec3> {
        val up = if (abs(n.y) < 0.999f) Vec3(0f, 1f, 0f) else Vec3(1f, 0f, 0f)
        val t = up.cross(n).normalized()
        val b = n.cross(t)
        return t to b
    }

    private fun toWorld(local: Vec3, n: Vec3): Vec3 {
        val (t, b) = orthonormalBasis(n)
        return (t * local.x + b * local.y + n * local.z).normalized()
    }

    private fun toLocal(world: Vec3, n: Vec3): Vec3 {
        val (t, b) = orthonormalBasis(n)
        return Vec3(world.dot(t), world.dot(b), world.dot(n))
    }

    private fun sampleCosine(seed: UIntArray): Vec3 {
        val u1 = nextFloat(seed)
        val u2 = nextFloat(seed)
        val r = sqrt(u1)
        val phi = 2f * PI.toFloat() * u2
        return Vec3(r * cos(phi), r * sin(phi), sqrt(max(1f - u1, 0f)))
    }

    private fun sampleGgxVndf(wo: Vec3, alpha: Float, seed: UIntArray): Vec3 {
        val u1 = nextFloat(seed)
        val u2 = nextFloat(seed)
        val vh = Vec3(alpha * wo.x, alpha * wo.y, wo.z).normalized()
        val lensq = vh.x * vh.x + vh.y * vh.y
        val t1 = if (lensq > 0f) Vec3(-vh.y, vh.x, 0f) * (1f / sqrt(lensq)) else Vec3(1f, 0f, 0f)
        val t2 = vh.cross(t1)
        val r = sqrt(u1)
        val phi = 2f * PI.toFloat() * u2
        val t1Len = r * cos(phi)
        var t2Len = r * sin(phi)
        val s = 0.5f * (1f + vh.z)
        t2Len = (1f - s) * sqrt(max(1f - t1Len * t1Len, 0f)) + s * t2Len
        val nh = t1 * t1Len + t2 * t2Len + vh * sqrt(max(1f - t1Len * t1Len - t2Len * t2Len, 0f))
        return Vec3(alpha * nh.x, alpha * nh.y, max(nh.z, 0f)).normalized()
    }

    private fun specularPdf(nDotH: Float, nDotV: Float, vDotH: Float, alpha: Float): Float {
        val d = ggxD(nDotH, alpha)
        val g1 = smithG1(nDotV, alpha)
        val pdfH = safeDiv(d * g1 * max(vDotH, 0f), nDotV)
        return safeDiv(pdfH, 4f * max(vDotH, 1e-8f))
    }

    private fun reflect(incident: Vec3, normal: Vec3): Vec3 {
        return (incident - normal * (2f * normal.dot(incident))).normalized()
    }

    fun sample(material: Surface, normal: Vec3, outgoing: Vec3, seed: UIntArray): Sample {
        val nDotV = normal.dot(outgoing)
        if (nDotV <= 0f) return Sample(Vec3(0f, 0f, 0f), Vec3(0f, 0f, 0f), 0f, false)

        if (
            material.linearRoughness <= 1f / 255f &&
            material.diffuseAlbedo.luminance() * material.diffuseWeight <= 1e-8f
        ) {
            val direction = reflect(outgoing * -1f, normal)
            val nDotL = max(normal.dot(direction), 0f)
            if (nDotL <= 1e-8f) return Sample(direction, Vec3(0f, 0f, 0f), 0f, true)
            return Sample(direction, schlickFresnel(material.specularF0, nDotV) * (1f / nDotL), 1f, true)
        }

        if (material.specularF0.luminance() <= 1e-8f) {
            val direction = toWorld(sampleCosine(seed), normal)
            val nDotL = max(normal.dot(direction), 0f)
            if (nDotL <= 1e-8f) return Sample(direction, Vec3(0f, 0f, 0f), 0f, false)
            val f = material.diffuseAlbedo * (1f / PI.toFloat()) * material.diffuseWeight.coerceIn(0f, 1f)
            return Sample(direction, f, nDotL / PI.toFloat(), false)
        }

        val alpha = clampRoughness(material.linearRoughness)
        val pDiffuse = diffuseSpecularMix(material)
        val lobeSelect = nextFloat(seed)

        val direction: Vec3
        val specular: Boolean
        if (lobeSelect < pDiffuse) {
            direction = toWorld(sampleCosine(seed), normal)
            specular = false
        } else {
            val woLocal = toLocal(outgoing, normal)
            val h = toWorld(sampleGgxVndf(woLocal, alpha, seed), normal)
            direction = reflect(outgoing * -1f, h)
            specular = true
        }

        val nDotL = normal.dot(direction)
        if (nDotL <= 1e-8f) return Sample(direction, Vec3(0f, 0f, 0f), 0f, specular)

        val f = evaluate(material, normal, outgoing, direction)
        val h = (outgoing + direction).normalized()
        val nDotH = max(normal.dot(h), 0f)
        val vDotH = max(outgoing.dot(h), 0f)
        val pdfSpecular = specularPdf(nDotH, nDotV, vDotH, alpha)
        val pdfDiffuse = nDotL / PI.toFloat()
        val pdf = pDiffuse * pdfDiffuse + (1f - pDiffuse) * pdfSpecular
        if (!(pdf > 0f) || !f.isFinite()) return Sample(direction, Vec3(0f, 0f, 0f), 0f, specular)
        return Sample(direction, f, pdf, specular)
    }

    /** Estimator weight f * cos / pdf used by ambient throughput. */
    fun throughputWeight(sample: Sample, normal: Vec3): Vec3 {
        if (sample.pdf <= 1e-8f) return Vec3(0f, 0f, 0f)
        val cosTheta = abs(normal.dot(sample.direction))
        return sample.f * (cosTheta / sample.pdf)
    }
}
