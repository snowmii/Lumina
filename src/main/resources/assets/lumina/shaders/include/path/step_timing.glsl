#ifndef LUMINA_PATH_STEP_TIMING_GLSL
#define LUMINA_PATH_STEP_TIMING_GLSL

#ifdef LUMINA_PROFILE_BOUNCE
const uint STEP_TOTAL = 0u, STEP_LOAD = 1u, STEP_TRACE = 2u, STEP_SPECULAR_DISTANCE = 3u, STEP_SKY = 4u;
const uint STEP_CONTEXT = 5u, STEP_GLASS = 6u, STEP_DECODE = 7u, STEP_HIT_WEIGHT = 8u, STEP_GRID = 9u;
const uint STEP_VISIT = 10u, STEP_CHOOSE_SETUP = 11u, STEP_CHOOSE_PICK = 12u, STEP_CHOOSE_PDF = 13u;
const uint STEP_CHOOSE_POINT = 14u, STEP_CHOOSE_POINT_CHECK = 15u, STEP_CHOOSE_EMITTED = 16u;
const uint STEP_CONTRIBUTION = 17u, STEP_PREPARE_TAIL = 18u, STEP_PREPARE_RETURN = 19u, STEP_SCATTER = 20u;
const uint STEP_SHADOW_TRACE = 21u, STEP_SHADOW_TRAIN = 22u, STEP_SHADOW_RETURN = 23u, STEP_HOP_END = 24u;
const uint STEP_IDLE = 25u, STEP_OUTPUT = 26u, STEP_COUNT = 128u, STEP_TIMING_SLOTS = 1024u;
const uint PATH_END = 32u, PATH_END_SKY = 0u, PATH_END_GLASS_BUDGET = 1u, PATH_END_GLASS_STOP = 2u;
const uint PATH_END_NO_GEOMETRY = 3u, PATH_END_BOUNCE_LIMIT = 4u, PATH_END_DISTANCE = 5u;
const uint PATH_END_NO_DIRECTION = 6u, PATH_END_DARK = 7u, PATH_END_ROULETTE = 8u, PATH_END_IRRADIANCE_CACHE = 9u;
const uint PATH_EVENT_KINDS = 4u, PATH_EVENT_DIFFUSE = 0u, PATH_EVENT_ROUGH_SPECULAR = 1u;
const uint PATH_EVENT_MIRROR = 2u, PATH_EVENT_GLASS = 3u, PATH_EVENTS = 48u, PATH_MAX_HOPS = 16u;

layout(std430, set = 0, binding = 26) buffer StepTiming { uint64_t stepTiming[]; };
uint64_t stepLap;
uint pathScatterEnd, pathScatterKind;

void stepTimingAdd(uint step, uint elapsed) {
    uint total = subgroupAdd(elapsed), lanes = subgroupBallotBitCount(subgroupBallot(true));
    if (subgroupElect()) {
        uint base = (((gl_LaunchIDEXT.x >> 5u) & (STEP_TIMING_SLOTS - 1u)) * STEP_COUNT + step) * 2u;
        atomicAdd(stepTiming[base], uint64_t(total));
        atomicAdd(stepTiming[base + 1u], uint64_t(lanes));
    }
}

void stepLapTo(uint step) { stepTimingAdd(step, uint(clockRealtimeEXT() - stepLap)); stepLap = clockRealtimeEXT(); }
void pathCount(uint slot, uint count) { for (;;) if (slot == subgroupBroadcastFirst(slot)) { stepTimingAdd(slot, count); break; } }
void pathRecord(uint hops, uint reason, uvec4 ev) {
    pathCount(PATH_END + reason, 0u);
    uint bucket = PATH_EVENTS + min(hops, PATH_MAX_HOPS) * PATH_EVENT_KINDS;
    for (uint k = 0u; k < PATH_EVENT_KINDS; ++k) pathCount(bucket + k, ev[k]);
}
#define STEP_BEGIN(name) uint64_t name = clockRealtimeEXT(); stepLap = name
#define STEP_END(step, name) stepTimingAdd(step, uint(clockRealtimeEXT() - name))
#define STEP_LAP(step) stepLapTo(step)
#define PATH_NOTE(statement) statement
#else
#define STEP_BEGIN(name)
#define STEP_END(step, name)
#define STEP_LAP(step)
#define PATH_NOTE(statement)
#endif

#endif
