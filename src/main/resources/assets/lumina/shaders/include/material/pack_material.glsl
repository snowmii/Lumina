#ifndef LUMINA_MATERIAL_PACK_MATERIAL_GLSL
#define LUMINA_MATERIAL_PACK_MATERIAL_GLSL

const float MIN_SOLID_IOR = 1.05;
const float MAX_SOLID_IOR = 3.0;
const float MAX_SOLID_F0 = ((MAX_SOLID_IOR - 1.0) / (MAX_SOLID_IOR + 1.0)) * ((MAX_SOLID_IOR - 1.0) / (MAX_SOLID_IOR + 1.0));
const uint FIRST_NAMED_METAL = 230u;
const uint FIRST_ALBEDO_METAL = 238u;
const uint UNSET_REFLECTANCE = 0u;
const uint DEFAULT_REFLECTANCE = 10u;

const vec3 NAMED_METALS[8] = vec3[8](
    vec3(0.531229, 0.512357, 0.495829),
    vec3(0.944230, 0.776102, 0.373402),
    vec3(0.912298, 0.913851, 0.919681),
    vec3(0.555597, 0.554537, 0.554779),
    vec3(0.925952, 0.720902, 0.504154),
    vec3(0.632484, 0.625937, 0.641479),
    vec3(0.678849, 0.642401, 0.588410),
    vec3(0.962000, 0.949468, 0.922073)
);

struct PackMaterial {
    vec3 specularF0;
    float diffuseWeight;
    float porosity;
    float subsurface;
    bool conductor;
};

uint reflectanceCode(vec4 props) { return uint(round(props.b * 255.0)); }

/** No transparent solid reflects more than MAX_SOLID_F0 head-on, so whatever does is a conductor and reflects in its own colour. */
bool isConductor(uint code) { return float(code) > MAX_SOLID_F0 * 255.0; }

PackMaterial decodePackMaterial(vec4 props, vec3 baseColor) {
    uint code = reflectanceCode(props), extra = uint(round(props.a * 255.0));
    float reflectance = float(code) / 255.0;
    if (!isConductor(code)) {
        float amount = float(extra & 63u) / 63.0;
        bool porous = (extra & 128u) != 0u;
        return PackMaterial(vec3(reflectance), 1.0, porous ? amount : 0.0, porous ? 0.0 : amount, false);
    }
    if (code >= FIRST_ALBEDO_METAL) return PackMaterial(baseColor, 0.0, 0.0, 0.0, true);
    if (code >= FIRST_NAMED_METAL) return PackMaterial(NAMED_METALS[code - FIRST_NAMED_METAL] * baseColor, 0.0, 0.0, 0.0, true);
    return PackMaterial(reflectance * baseColor, 1.0 - reflectance, 0.0, 0.0, true);
}

float packGlassIor(vec4 props, float fallback) {
    uint code = reflectanceCode(props);
    if (code == UNSET_REFLECTANCE || code == DEFAULT_REFLECTANCE || isConductor(code)) return fallback;
    float s = sqrt(float(code) / 255.0);
    return clamp((1.0 + s) / (1.0 - s), MIN_SOLID_IOR, MAX_SOLID_IOR);
}

#endif
