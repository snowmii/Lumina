vec3 directionalSpecularGuide(LuminaSurface material, vec3 normal, vec3 outgoing) {
    float nDotV = clamp(abs(dot(normal, outgoing)), 0.0, 1.0);
    return luminaExactDelta(material) ? luminaSchlickFresnel(material.specularF0, nDotV)
        : luminaEnvBRDFApprox(material.specularF0, luminaClampRoughness(material.linearRoughness), nDotV);
}
