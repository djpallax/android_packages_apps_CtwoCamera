# How photos are improved

[En español](mejora.es.md)

## In short
Classic algorithms merge and develop the picture, and a small neural network of our own removes the noise on the NPU. Another small part learns from you: it decides between the improved photo and the camera's, from what you choose. Everything stays on the phone.

## Steps
1. **Capture.** The shutter saves the camera's photo and 8 RAW frames in a row. The camera's photo is in the gallery from the start.
2. **Queue** (`Later`, `ImproveService`). "Now" starts by itself, "Later" waits for you. One photo at a time, on half the cores. It waits while you shoot or record, when the phone is hot, and below 15 % battery unless charging.
3. **Merge** (`merge`, in `jni/raw.cpp`). Takes the sharpest frame, aligns the others in tiles and averages them. What moved is left out.
4. **Network** (`jni/npu.cpp`). Removes the noise of the merge on the NPU, in about a second. Defective pixels are fixed before. Without an NPU this step is skipped, and the next one cleans by itself. The DNG keeps the merge untouched.
5. **Develop** (`develop`). Corrects shading and defective pixels, builds the color and cleans noise by size of detail. Noise is measured in the photo itself and removed only where it would show.
6. **Lens** (`unwarp`). Straightens the ultrawide. The camera reports no distortion: it was fitted to its own photos.
7. **Color and light** (`matchColor`). Taken from the camera's photo, area by area. The RAW frames bring detail and less noise.
8. **Decision** (`compare`, `Taste`). The two are compared and one goes to the gallery. The other is kept for 30 days so you can switch.

## The rule
The improved photo is measured against the camera's. It passes if any of these holds:

| Rule | Detail | Grain | Recovered light |
|---|---|---|---|
| More detail | over 1.05x | | |
| Cleaner | over 0.70x | under 0.80x | |
| Brings back blown sky or lights | over 0.60x | | over 1.5 % of the photo |

## What it learns
In "Photos to improve", **Compare** shows both and you keep one. Each choice stores seven numbers and no picture: detail, grain, recovered light, ISO, whether it was 0.5x, whether it was 3x, and a constant. It also stores what the rule had said.

A logistic regression that starts from the rule is fitted to them. One choice moves it little; several alike change it for that kind of photo. It keeps the last 300, and "Forget what it learnt" erases them.

Correct guesses in a simulation, by number of choices made:

| Simulated taste | 0 | 5 | 15 | 40 |
|---|---|---|---|---|
| Always the original at 0.5x | 76 % | 89 % | 93 % | 100 % |
| Always the improved one at high ISO | 88 % | 88 % | 93 % | 96 % |
| Always the improved one | 63 % | 92 % | 100 % | 100 % |
| Random | 52 % | 53 % | 50 % | 48 % |

These tastes are made up and very clear-cut. Expect less with a real person.

It does not learn to process the picture better: choosing between two photos says which one is liked, not what to fix.

## The network
A small U-Net: 750,000 parameters, 18 operations, 760 KB. It was trained from scratch for these sensors, with about 20 scenes ([how to train it](training.md)). It gets the merged RAW in tiles of 512x512 and how much noise to expect in each place, and returns the noise. A tenth of it is left on purpose: a little grain looks better than none.

**Real noise**, on six bursts it never saw: on average it leaves 11 % of the error due to noise (6 % in the best one, 18 % in the worst).

**Against the camera's photo**, at dusk, by the same measure the rule uses:

| Lens | Photo | Detail, before | Detail, with the network | Grain, before | Grain, with the network |
|---|---|---|---|---|---|
| 1x | Stones | 0.66x | 1.48x | 0.38x | 0.24x |
| 1x | Wall | 1.03x | 1.46x | 0.45x | 0.75x |
| 3x | Hose | 0.70x | 1.23x | 0.25x | 0.25x |
| 0.5x | Ground | 1.59x | 1.47x | 0.99x | 0.52x |
| 0.5x | Ground | 1.06x | 1.45x | 0.65x | 0.74x |

In very dark scenes the camera's photo often still wins, and the rule keeps it.

**Time** for 12 MP: about 1.2 s on the NPU, and 1.1 s more the first time, while the phone compiles the network.

### What the NPU needs
- It uses the QNN 2.20 runtime of the firmware, through the C interface. The app includes no Qualcomm library.
- The ROM has to let apps read those libraries: `same_process_hal_file` in the device tree.
- This runtime rejected our networks in floating point: weights are 8 bit and activations 16 bit.

### Also tried
[NAFNet](https://github.com/megvii-research/NAFNet) (width 32) with LiteRT 2.5.0 takes 131 ms per 256x256 tile on the GPU, close to 40 seconds per photo, and lost between two thirds and three quarters of the detail on four photos with enough light. It is not used.

## What could still be trained
- **This network, with more scenes.** About 20 is few.
- **On the phone:** how strongly to clean and sharpen, from your choices.
