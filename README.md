# Lumina

Terrain ray acceleration architecture, lifetime invariants and regular-world streaming verification are documented in [Chunk streaming and ray acceleration](docs/chunk-acceleration.md).

## Setup

Use JDK 25 and keep the sibling `mc-dlss` and `vk-lib` checkouts beside Lumina for the current composite build. Install a Vulkan SDK providing `glslc` (or set `VULKAN_SDK`). The mc-dlss build provisions its Streamline SDK and native bridge. Run `gradlew.bat check` before `gradlew.bat runClient`.

At runtime mc-dlss is optional: Lumina renders through the Vulkan backend without it. When installed, mc-dlss adds DLSS ray reconstruction. vk-lib remains required.

## PBR surface relief

Opaque surfaces use shared parallax occlusion mapping in primary shading and ray-traced
reflections/GI, using height from [LabPBR `_n` alpha](https://shaderlabs.org/wiki/LabPBR_Material_Standard).
Pause menu → **Lumina Options → PBR depth multiplier** adjusts relief live from 0x
(off) to 10x in 0.25x steps. The default is 1x; try 4x for shallow maps such as SPBR.
The value is saved as `pbrDepthMultiplier` in `config/lumina.json`. Each 1x corresponds
to a maximum depth of `0.05` blocks. Missing maps stay flat; glass is excluded.
The existing normal/AO atlas stores normal XY in RG, height in B, and AO in A.
A raised one-texel sprite/frame rim prevents atlas bleed, and relief fades at grazing angles
and when the sampling budget is exceeded. Silhouettes, cast shadows, and hit distances
still use the actual triangles, preserving the existing acceleration and depth contracts.

Check with `gradlew.bat test compileHwReflectionShader compileHwTakerShader compileHwResolveShader`.

## Tracer

The production tracer uses ordinary BSDF-sampled taker paths plus one fresh direct sun NEE sample at each eligible surface. Sun disk endpoints and NEE use complementary power-heuristic MIS. Block emitters are discovered by taker rays and retain their full emission. There is no emitter catalog, spatial selection, reservoir history, or discovery probability. Sampling experiments are deferred to the sibling tracer-test project.

Checkerboard GI and half-resolution later bounces remain optional reconstruction modes. The default traces every pixel and all configured bounces. Reduced-rate modes reconstruct the current frame from neighbouring samples and can lose detail at geometry boundaries; they do not carry GI history across frames. Glass, sharp reflections and emitters remain full rate.

Run `python src/test/shaders/path_selection.py` for independent sun/BSDF MIS integral checks. Supplemental shader scripts require ModernGL; `gradlew.bat check` runs the headless JVM suite and compiles production shaders.

## Ray-hit records

Every BLAS triangle carries one 48-byte packed record (`include/triangle_record.glsl`,
`TriangleRecord.kt`): UVs as float bits, layer/tiling/handedness flags, encoded emission,
snorm16 normal and tangent, unorm8 tint. Candidate alpha tests load two 16-byte words; a committed
hit loads three. `python src/test/shaders/ray_hit_filter.py` checks the decode against the frozen reference.

## RenderDoc (frame capture)

Lumina already runs Minecraft on the Vulkan backend. Use Loom’s RenderDoc tasks with the
local **1.45** install under `tools/renderdoc` (gitignored) so the capture UI matches the
registered `VK_LAYER_RENDERDOC_Capture` layer.

```bat
gradlew.bat verifyRenderDoc
gradlew.bat startRenderDocUI
gradlew.bat runClientRenderDoc
```

`verifyRenderDoc` downloads 1.45 if needed and checks layer registration. If registration
is broken, run as Administrator:

```bat
tools\renderdoc\RenderDoc_1.45_64\renderdoccmd.exe vulkanlayer --register --system
```

In-game, press **F12** / **Print Screen** once GI is running. Captures land under
`run/renderdoc/lumina_frame*.rdc`. `runClientRenderDoc` turns DLSS off by default
(`-Pmc.dlss.enabled=true` to keep it). Quit overlays that inject Vulkan layers (RTSS,
OBS, Steam overlay, Nsight) before capturing — they fight RenderDoc’s layer.

For stage timing across many frames, prefer `profilePipeline` below. RenderDoc is for
inspecting a single frame’s dispatches, barriers, and resources.

## GPU profiling

Run `gradlew.bat profilePipeline`. It uses the normal Loom `runClient` task and its
existing `run/` directory, world, resource packs and DLSS settings. After 20 seconds
in the world with zero extra RT warmup frames, it captures 600 RT frames and writes a self-contained HTML report,
raw JSON and CSV under `build/reports/gpu/`. The game closes automatically after capture. Open the HTML to see
stage averages/p95/max, frame history and nested intervals; load another JSON with
the report's file picker. Override counts with `-Pprofile.frames=1200 -Pprofile.warmup=300`
and the startup delay with `-Pprofile.delaySeconds=60`. Frame data includes render
resolution, bounce/sample counts, relief multiplier and trace distance.

Captures also save CPU scopes and start-to-start frame intervals, joined to delayed
GPU results by frame ID. The report includes CPU work, lock waits, and frame pacing;
`-cpu.csv` contains those measurements separately. CPU and GPU timeline origins are
independent. A long CPU scope can include blocking or a JVM pause, not just useful work.
For stutter diagnosis use `-Pprofile.taker=false -Pprofile.frames=3000`, reproduce
the movement/chunk updates, and inspect `wall/frame-interval`, `cpu/frame-limiter`,
`cpu/present`, `cpu/submit`, `cpu/tasks`, `cpu/world-chunks`, `cpu/accel-plan`,
`cpu/accel-commit`, `cpu/scene-lock`, `cpu/accel-lock`, `cpu/accel-sync`, and the matching GPU frame. Disable shader probes
for this run so their periodic overhead does not contaminate the frame-time tail.

Pipeline durations use Vulkan `VK_QUERY_TYPE_TIMESTAMP`, TOP/BOTTOM timestamps and
the device's `timestampPeriod`. Results are polled on later frames without waiting;
incomplete/exhausted frames are excluded. Intervals include dependency waits and can
overlap. Parent totals already include children; do not add rows as exclusive costs.
Nanoseconds are the data unit, not a guarantee of 1 ns hardware resolution.

Enable `-Pprofile.taker=true` for the **Inside Taker** table. It uses
`VK_KHR_shader_clock` probes: one rotating pixel per
32×32 tile, every 31st eligible frame. It covers primary decode, ray generation,
nearest-hit traversal, candidate alpha tests, committed material filtering, mirror
guides, sky, attenuation, emission, dielectric/BSDF scattering, roulette, output,
and query steps 1–16. Shader ticks have unspecified units and are reported separately
from dispatch nanoseconds. These are sampled invocation intervals, not exclusive
wall time; probes affect the shader. Instrumented frames are excluded from stage
statistics by default and remain available in the timeline. The Taker CSV contains
ticks and call counts. Use `-Pprofile.taker=false` for query-only profiling or devices
without shader-clock support. Ordinary `runClient` uses the original shader.

Checks: `gradlew.bat test --tests me.snowmii.lumina.PipelineCaptureTest` and, with
`VKLIB_TEST_GPU=1`, `gradlew.bat :vk-lib:test --tests me.snowmii.vklib.ProfilerGpuTest`.

### Nsight Graphics GPU Trace
Run `gradlew.bat profileNsight` to launch the client directly under the NVIDIA Nsight Graphics GPU Trace Profiler.
The task locates `ngfx.exe`, prepares the Loom JVM argument bundle, joins your singleplayer world, warms up shaders (default 60s), collects 500 ms of hardware PM counters and SM warp metrics, and auto-exports results into `docs/reports`.

Options:
- `-Pnsight.name=<name>`: Directory name in `docs/reports` (defaults to `nsight-trace-<timestamp>`).
- `-Pnsight.delayMs=60000`: Warmup delay in milliseconds before trace triggers (defaults to 60000).
- `-Pnsight.durationMs=500`: Trace capture duration in milliseconds (defaults to 500).
- `-Pnsight.world="New World"`: Singleplayer world to launch into (`none` to stay on title screen).
- `-Pnsight.width=2560 -Pnsight.height=1440`: Window resolution (defaults to 2560×1440).
- `-Pprofile.skipAtlasAnimation=true`: Disable atlas texture animation during trace.
- `-Pnsight.openUi=true`: Automatically open the resulting `.ngfx-gputrace` in the Nsight Graphics GUI upon completion.

Run `gradlew.bat startNsightUI` to launch the Nsight Graphics GUI directly (optionally with `-Pnsight.trace=reports/.../trace.ngfx-gputrace`).

## License

Lumina is available under the CC0 license; see LICENSE.
