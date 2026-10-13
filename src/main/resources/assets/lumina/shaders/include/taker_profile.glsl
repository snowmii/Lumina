#ifdef LUMINA_PROFILE_TAKER
// One rotating invocation per 32x32 tile. Each owns its records: no cross-invocation atomics.
layout(set = 0, binding = 24, std430) buffer TakerProfileData { uvec4 takerProfile[]; };
bool takerProfileActive = false;
uint takerProfileBase = 0u;
// Host-visible counter RMWs are ~1200 ticks each. Sum here, store once after the timed work.
uvec4 takerProfileLocal[37];
void takerProfileInit(ivec2 pixel, ivec2 size, int frame) {
    ivec2 selected = ivec2(frame & 31, (frame >> 5) & 31);
    takerProfileActive = all(lessThan(pixel, size)) && all(equal(pixel & 31, selected));
    // 37 records per tile; query step i lives at record 19 + i, learned light NEE at 35/36. Matches TakerProfiler.kt.
    takerProfileBase = uint((pixel.y / 32) * ((size.x + 31) / 32) + pixel.x / 32) * 37u;
    if (takerProfileActive) {
        for (uint i = 0u; i < 37u; ++i) takerProfileLocal[i] = uvec4(0u);
    }
}
uvec2 takerProfileClock() { return takerProfileActive ? clockRealtime2x32EXT() : uvec2(0u); }
void takerProfileAdd(uint stage, uvec2 delta) {
    uvec4 old = takerProfileLocal[stage];
    uint low = old.x + delta.x;
    takerProfileLocal[stage] = uvec4(low, old.y + delta.y + uint(low < old.x), old.z + 1u, 0u);
}
void takerProfileFlush() {
    if (!takerProfileActive) return;
    for (uint i = 0u; i < 37u; ++i) {
        uvec4 old = takerProfile[takerProfileBase + i];
        uvec4 value = takerProfileLocal[i];
        uint low = old.x + value.x;
        takerProfile[takerProfileBase + i] = uvec4(low,
            old.y + value.y + uint(low < old.x), old.z + value.z, 0u);
    }
}
void takerProfileEnd(uint stage, uvec2 begin) {
    if (!takerProfileActive) return;
    uvec2 end = clockRealtime2x32EXT();
    takerProfileAdd(stage, uvec2(end.x - begin.x, end.y - begin.y - uint(end.x < begin.x)));
}
void takerProfileQueryEnd(uint step, uvec2 begin) {
    if (!takerProfileActive) return;
    uvec2 end = clockRealtime2x32EXT();
    uvec2 delta = uvec2(end.x - begin.x, end.y - begin.y - uint(end.x < begin.x));
    takerProfileAdd(3u, delta);
    takerProfileAdd(19u + step, delta);
}
#define LUMINA_PROFILE_BEGIN(name) uvec2 name = takerProfileClock()
#define LUMINA_PROFILE_END(stage, name) takerProfileEnd(uint(stage), name)
#define LUMINA_PROFILE_INIT(pixel, size, frame) takerProfileInit(pixel, size, frame)
#define LUMINA_PROFILE_QUERY_END(step, name) takerProfileQueryEnd(uint(step), name)
#define LUMINA_PROFILE_FLUSH() takerProfileFlush()
#else
#define LUMINA_PROFILE_BEGIN(name)
#define LUMINA_PROFILE_END(stage, name)
#define LUMINA_PROFILE_INIT(pixel, size, frame)
#define LUMINA_PROFILE_QUERY_END(step, name)
#define LUMINA_PROFILE_FLUSH()
#endif
