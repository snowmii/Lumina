#ifndef LUMINA_PATH_STEP_TIMING_GLSL
#define LUMINA_PATH_STEP_TIMING_GLSL

// Step ids; BounceStepTiming.STEPS on the CPU names them in the same order.
const uint STEP_TOTAL = 0u;
const uint STEP_LOAD = 1u;
const uint STEP_TRACE = 2u;
const uint STEP_SPECULAR_DISTANCE = 3u;
const uint STEP_SKY = 4u;
const uint STEP_CONTEXT = 5u;
const uint STEP_GLASS = 6u;
const uint STEP_DECODE = 7u;
const uint STEP_HIT_WEIGHT = 8u;
const uint STEP_GRID = 9u;
const uint STEP_VISIT = 10u;
const uint STEP_CHOOSE_SETUP = 11u;
const uint STEP_CHOOSE_PICK = 12u;
const uint STEP_CHOOSE_PDF = 13u;
const uint STEP_CHOOSE_POINT = 14u;
const uint STEP_CHOOSE_POINT_CHECK = 15u;
const uint STEP_CHOOSE_EMITTED = 16u;
const uint STEP_CONTRIBUTION = 17u;
const uint STEP_PREPARE_TAIL = 18u;
const uint STEP_PREPARE_RETURN = 19u;
const uint STEP_SCATTER = 20u;
const uint STEP_SHADOW_TRACE = 21u;
const uint STEP_SHADOW_TRAIN = 22u;
const uint STEP_SHADOW_RETURN = 23u;
const uint STEP_HOP_END = 24u;
const uint STEP_IDLE = 25u;
const uint STEP_OUTPUT = 26u;

// Path counters share the step slots: lanes count paths, the time field counts events.
const uint PATH_END = 32u;
const uint PATH_END_SKY = 0u;
const uint PATH_END_GLASS_BUDGET = 1u;
const uint PATH_END_GLASS_STOP = 2u;
const uint PATH_END_NO_GEOMETRY = 3u;
const uint PATH_END_BOUNCE_LIMIT = 4u;
const uint PATH_END_DISTANCE = 5u;
const uint PATH_END_NO_DIRECTION = 6u;
const uint PATH_END_DARK = 7u;
const uint PATH_END_ROULETTE = 8u;
const uint PATH_EVENT_KINDS = 4u;
const uint PATH_EVENT_DIFFUSE = 0u;
const uint PATH_EVENT_ROUGH_SPECULAR = 1u;
const uint PATH_EVENT_MIRROR = 2u;
const uint PATH_EVENT_GLASS = 3u;
const uint PATH_EVENTS = 48u;
const uint PATH_MAX_HOPS = 16u;
const uint STEP_COUNT = 128u;

#ifdef LUMINA_PROFILE_BOUNCE
layout(std430, set = 0, binding = 26) buffer StepTiming { uint64_t stepTiming[]; };
const uint STEP_TIMING_SLOTS = 1024u;

// Adds the lanes' elapsed nanoseconds and their count; one atomic pair per converged group of a warp,
// spread over slots by warp so the atomics do not queue on one address.
void stepTimingAdd(uint step, uint elapsed) {
    uint total = subgroupAdd(elapsed);
    uint lanes = subgroupBallotBitCount(subgroupBallot(true));
    if (subgroupElect()) {
        uint base = (((gl_LaunchIDEXT.x >> 5u) & (STEP_TIMING_SLOTS - 1u)) * STEP_COUNT + step) * 2u;
        atomicAdd(stepTiming[base], uint64_t(total));
        atomicAdd(stepTiming[base + 1u], uint64_t(lanes));
    }
}

// Laps cover the shader back to back: each charges the time since the previous lap, so a wait lands on the
// step where the lane stalls. A lap restarts after its own bookkeeping, which only TOTAL sees.
uint64_t stepLap;
void stepLapTo(uint step) {
    stepTimingAdd(step, uint(clockRealtimeEXT() - stepLap));
    stepLap = clockRealtimeEXT();
}
#define STEP_BEGIN(name) uint64_t name = clockRealtimeEXT(); stepLap = name
#define STEP_END(step, name) stepTimingAdd(step, uint(clockRealtimeEXT() - name))
#define STEP_LAP(step) stepLapTo(step)

uint pathScatterEnd;
uint pathScatterKind;
// stepTimingAdd sums the whole group into one slot, so lanes with different slots take turns.
void pathCount(uint slot, uint count) {
    for (;;) {
        if (slot == subgroupBroadcastFirst(slot)) {
            stepTimingAdd(slot, count);
            break;
        }
    }
}

void pathRecord(uint hops, uint reason, uvec4 events) {
    pathCount(PATH_END + reason, 0u);
    uint bucket = PATH_EVENTS + min(hops, PATH_MAX_HOPS) * PATH_EVENT_KINDS;
    for (uint kind = 0u; kind < PATH_EVENT_KINDS; ++kind) pathCount(bucket + kind, events[kind]);
}
#define PATH_NOTE(statement) statement
#else
#define STEP_BEGIN(name)
#define STEP_END(step, name)
#define STEP_LAP(step)
#define PATH_NOTE(statement)
#endif

#endif
