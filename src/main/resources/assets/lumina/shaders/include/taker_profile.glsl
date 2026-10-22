#ifdef LUMINA_PROFILE_TAKER
// One rotating invocation per 32x32 tile. Each owns its records: no cross-invocation atomics.
layout(set = 0, binding = 24, std430) buffer TakerProfileData { uvec4 takerProfile[]; };
// Must match TAKER_PROFILE_RECORDS in TakerProfiler.kt.
const uint TAKER_PROFILE_RECORDS = 23u; // T8PROBE
// Child stages count only inside their parent: shared helpers (water exits, fog connections)
// otherwise add child time that no inclusive parent row contains.
const uint TAKER_SCOPE_QUERY = 1u;  // stage 1 parents stages 2-7
const uint TAKER_SCOPE_SHADOW = 2u; // stage 12 parents stages 13-17
bool takerProfileActive = false;
uint takerProfileBase = 0u;
uint takerProfileScope = 0u;
// Host-visible counter RMWs are ~1200 ticks each. Sum here, store once after the timed work.
uvec4 takerProfileLocal[TAKER_PROFILE_RECORDS];
void takerProfileInit(ivec2 pixel, ivec2 size, int frame) {
    ivec2 selected = ivec2(frame & 31, (frame >> 5) & 31);
    takerProfileActive = all(lessThan(pixel, size)) && all(equal(pixel & 31, selected));
    takerProfileBase = uint((pixel.y / 32) * ((size.x + 31) / 32) + pixel.x / 32) * TAKER_PROFILE_RECORDS;
    takerProfileScope = 0u;
    if (takerProfileActive) {
        for (uint i = 0u; i < TAKER_PROFILE_RECORDS; ++i) takerProfileLocal[i] = uvec4(0u);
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
    for (uint i = 0u; i < TAKER_PROFILE_RECORDS; ++i) {
        uvec4 old = takerProfile[takerProfileBase + i];
        uvec4 value = takerProfileLocal[i];
        uint low = old.x + value.x;
        takerProfile[takerProfileBase + i] = uvec4(low,
            old.y + value.y + uint(low < old.x), old.z + value.z, 0u);
    }
}
void takerProfileEnd(uint stage, uvec2 begin) {
    if (!takerProfileActive) return;
    uint required = stage >= 2u && stage <= 7u ? TAKER_SCOPE_QUERY
        : stage >= 13u && stage <= 17u ? TAKER_SCOPE_SHADOW : 0u;
    if ((takerProfileScope & required) != required) return;
    uvec2 end = clockRealtime2x32EXT();
    takerProfileAdd(stage, uvec2(end.x - begin.x, end.y - begin.y - uint(end.x < begin.x)));
}
#define LUMINA_PROFILE_BEGIN(name) uvec2 name = takerProfileClock()
#define LUMINA_PROFILE_END(stage, name) takerProfileEnd(uint(stage), name)
#define LUMINA_PROFILE_SCOPE_BEGIN(name, scope) uvec2 name = takerProfileClock(); takerProfileScope |= (scope)
#define LUMINA_PROFILE_SCOPE_END(stage, name, scope) takerProfileScope &= ~(scope); takerProfileEnd(uint(stage), name)
#define LUMINA_PROFILE_INIT(pixel, size, frame) takerProfileInit(pixel, size, frame)
#define LUMINA_PROFILE_FLUSH() takerProfileFlush()
#else
#define LUMINA_PROFILE_BEGIN(name)
#define LUMINA_PROFILE_END(stage, name)
#define LUMINA_PROFILE_SCOPE_BEGIN(name, scope)
#define LUMINA_PROFILE_SCOPE_END(stage, name, scope)
#define LUMINA_PROFILE_INIT(pixel, size, frame)
#define LUMINA_PROFILE_FLUSH()
#endif
