# Lumina

Lumina enables Real-Time Hardware PTGI (Path Tracing Global Illumination) for Minecraft Java Edition,\
Only [mc-dlss](https://github.com/snowmii/mc-dlss) denoising is supported for now.\
Conventional Minecraft optimization mods (Sodium, entity culling, etc.) are **not needed** as path tracing requires a very different sets of optimizations.\
Lumina Will support all versions of Minecraft java edition from 26.3 and onwards. \

Any feature request / bug report / contributions are welcomed. Lumina is still in early development state so expect breakages.

## Features

![on-off.jpg](.github/on-off.jpg)
- Fully path traced image with everything in the render distance. \
  Lumina runs the game's own renderers and captures what they draw, so most modded entities, block entities and particles should come through too.
  I haven't tested that with other mods but it already works well on servers with custom features.
- Supports LabPBR 1.3 packs. Comes with a clumsy adapter for light sources not covered by packs.
- Supports HDR output.
- View independent Light sampling / caching powered by one world-space hash grid that covers every eligible surfaces.

Pending features ranked by priority:
- Full rendering parity with Minecraft
- Volumetric fog / clouds
- Custom sky for nether and end dimensions. (Looking for cool ideas)
- Post-processing effects
- An WIP experimental pt method that is 2x faster in theory
- Custom denoiser (Ray Reconstruction is very costly for how fast path tracing works on minecraft geometry, accounting for ~40% of the total frame time at 2k quality mode)
- Caustics / Dispersions (This one's pain in the ass I don't wanna add this)

## Comparison

![The same cave in Lumina, Caustica, RTX Remix and Radiance](.github/comparison.jpg)

Cave view from the benchmarks below, rotrBLOCKS 128x, noon. Sun angle, exposure and tone mapping are each mod's own.
World by BlockWorks for NVIDIA RTX Remix, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

## Benchmarks

RTX 5070 Ti, 2560×1440, DLSS Quality with Ray Reconstruction, render distance 32, 3 diffuse bounces, no frame generation.
Average of four views in the RTX Remix showcase world. Percentages are relative to Lumina, lower is better.

**SPBR**

| Renderer | Frame time | FPS | PT time* | 1% low | VRAM |
| --- | --- | --- | --- | --- | --- |
| **Lumina 1.0.0** | **6.3 ms** | **160** | **3.7 ms** | **7.0 ms** | **3.0 GiB** |
| Caustica 0.1.1 | 7.2 ms (+16%) | 138 | 4.7 ms (+26%) | 8.6 ms (+22%) | 4.2 GiB (+40%) |
| Radiance 0.1.6-alpha | 12.4 ms (+99%) | 81 | 9.9 ms (+165%) | 20.3 ms (+190%) | 6.1 GiB (+101%) |
| RTX Remix 0.2.0 | 12.8 ms (+105%) | 78 | 10.3 ms (+177%) | 14.1 ms (+101%) | 4.9 GiB (+62%) |

**rotrBLOCKS 128x**

| Renderer | Frame time | FPS | PT time* | 1% low | VRAM |
| --- | --- | --- | --- | --- | --- |
| **Lumina 1.0.0** | **6.7 ms** | **149** | **4.2 ms** | **8.8 ms** | **5.8 GiB** |
| Caustica 0.1.1 | 7.9 ms (+17%) | 127 | 5.3 ms (+27%) | 9.3 ms (+7%) | 9.5 GiB (+65%) |
| Radiance 0.1.6-alpha | 15.1 ms (+124%) | 66 | 12.6 ms (+199%) | 25.4 ms (+190%) | 9.1 GiB (+57%) |
| RTX Remix 0.2.0 | 18.0 ms (+168%) | 55 | 15.5 ms (+269%) | 20.6 ms (+135%) | 7.2 GiB (+25%) |

\* Ray Reconstruction is a fixed cost at a given resolution. It takes ~2.5 ms independent of the renderer used, and the same 2.5 ms is
subtracted from every renderer for real tracing performance comparison. The others were not measured separately.

<details>
<summary>Per-view results and methodology</summary>

Average frame time in ms:

| SPBR | Cave | Ruins | Forest | Shore |
| --- | --- | --- | --- | --- |
| **Lumina** | **7.0** | **5.9** | **5.9** | **6.2** |
| Caustica | 7.5 (+8%) | 7.2 (+22%) | 7.0 (+18%) | 7.2 (+15%) |
| Radiance | 12.5 (+80%) | 12.5 (+112%) | 13.4 (+125%) | 11.4 (+83%) |
| RTX Remix | 14.6 (+110%) | 11.4 (+93%) | 12.7 (+114%) | 12.7 (+104%) |

| rotrBLOCKS 128x | Cave | Ruins | Forest | Shore |
| --- | --- | --- | --- | --- |
| **Lumina** | **7.5** | **6.3** | **6.6** | **6.6** |
| Caustica | 8.4 (+12%) | 7.4 (+18%) | 8.0 (+21%) | 7.7 (+17%) |
| Radiance | 14.6 (+95%) | 14.8 (+136%) | 18.0 (+173%) | 13.0 (+97%) |
| RTX Remix | 20.6 (+175%) | 14.7 (+134%) | 18.0 (+173%) | 18.9 (+187%) |

- **System:** i7-12700K, 32 GB RAM, driver 621.47, Windows 11. SDR, VSync off, noon, ticks frozen. GPU-limited in every run.
- **Sampling:** one launch per renderer and pack, two 20 s recordings per view, frame times from the game loop.
  Launches of the same Lumina build have varied by 0.4 ms in this setup and by up to 2 ms in earlier benchmarks.
- **Outliers:** in the rotrBLOCKS Cave view, the second recording was 2.8 ms (RTX Remix) and 2.7 ms (Radiance) slower than the first.
- **Bounces:** the others have a single bounce limit, set to 3 (default: Radiance 3, Caustica and RTX Remix 4). Lumina limits
  diffuse bounces separately: 3 diffuse, 7 in total. Its light sampling, cache and reflection settings were above default.
- **RTX Remix:** shipped defaults for sparse rendering (less than one sample per pixel), NRC and distance fade (70–80% of render
  distance). Volumetrics off. No Copper Beacons, which only it renders, are in view.
- **Radiance:** SHaRC on, ReSTIR at its default "performance" resolution, volumetric light off.
- **VRAM:** highest reading per process.
- **Versions:** Lumina on 26.3, Caustica on 26.2, Radiance on 1.21.4, RTX Remix on 1.21.1. The last two used SPBR Legacy.
- **World:** [RTX Remix showcase world](https://github.com/NVIDIAGameWorks/rtx-remix-minecraft) by BlockWorks, CC BY 4.0.

</details>

## Requirements

- A GPU that supports hardware path tracing. Currently only tested on Windows with an RTX 5070 Ti.
- Java 25, Fabric API and Fabric Language Kotlin.
- mc-dlss 2.0.0 or newer. Optional, but it is the only denoiser.

## Build from source

Windows only. Install JDK 25 and the [LunarG Vulkan SDK](https://vulkan.lunarg.com/sdk/home#windows) (including `glslc`),
then check out [mc-dlss](https://github.com/snowmii/mc-dlss) beside Lumina and install its build requirements.

And run:
```powershell
.\gradlew.bat build
```

## License

[MIT](LICENSE).
