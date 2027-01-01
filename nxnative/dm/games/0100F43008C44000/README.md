<!-- game facts: made by docs/gen_tables.py from android.tsv; edit android.tsv, not this block -->
# Pokémon Legends: Z-A

![Pokémon Legends: Z-A](../../../../docs/images/pokemon-legends-z-a.jpg)

| | |
|---|---|
| Status | **playable** |
| Title ID | `0100F43008C44000` |
| Tested with nx2android | `v0.3.0` |
| Tested build and device | v393216 Lenovo Legion Y700 TB322FC (Snapdragon 8 Elite, Adreno 830, Android 16) |
| App package | `org.nx2a.plza` |

The profile sets these for you (`android.tsv`); a player changes the pause menu ones in the game, and the env rows in the data pack's `env.txt`:

| Row | What it does |
|---|---|
| `display=1` | pause menu default on first launch: display |
| `DM_FPS_HOLD=off` | "off" = no frame hold; any other value holds |
| `DM_VK_CB_DRAWS=32` | split the frame into command buffers every N draws (128), only before passes with a new depth image; `0` = never |
| `DM_FPS_CHOICE=1` | 1 = the pause menu's Game tab has a Frame rate row, 30 or 60 fps, which sets DM_FPS_TARGET while the game runs (settings.txt fps_target=) |
| `DM_MATCH_DISPLAY=1` | 1 = dynamically patch supported games' resolution table at launch to match the device's display aspect ratio (0 = keep original 16:9 targets) |
| `DM_UI_THEME=lumiose` | overlay UI palette name: unset keeps the default nx2android palette; "lumiose" selects pale panels, indigo controls, lime and cyan accents |
| `DM_SHADER_PREP=1` | 1 = skippable and resumable first-run shader and compute pipeline warm-up before starting the game (shader_prep_android.c) |

Read the profile's porting log in the comment header of [`android.tsv`](android.tsv). Back to the [games list](../../../../README.md#games).
<!-- end of the game facts -->

## Game version

- Update 2.0.2.
- The profile was checked with `v393216` (the `tested` row of android.tsv).

## Frame rate

- 30 fps (as on Switch).

## Tested devices

| Device | GPU | Vulkan driver | Game version | nx2android | Result |
|---|---|---|---|---|---|
| Lenovo Legion Y700 TB322FC (Snapdragon 8 Elite, Adreno 830, Android 16) | Adreno 830 | not recorded | 2.0.2 (v393216) | `v0.3.0` | playable |

What was tested:

- **tested to Lumiose station**: the city and battles not checked yet.

## Options

- The pause menu groups settings into Graphics, Controls, HUD and Saves. Graphics includes the GPU driver picker and shader preparation; Controls includes the touch layout editor and controller labels.
- The Lumiose theme uses pale panels, indigo controls, lime accents and optional artwork from the supplied game files. Game and menu surfaces extend across the display cutout. Display defaults to Fill; choose Fit to preserve the whole picture without cropping.
- Shader preparation can be skipped and resumes on a later launch for the same GPU driver and shader bundle.

## Quirks and known issues

- Not recorded.
