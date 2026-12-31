# How photos are improved

[En español](mejora.es.md)

## In short
The picture is processed by classic algorithms, not by a neural network. One small part does learn: it decides between the improved photo and the camera's, from what you choose. Everything stays on the phone.

## Steps
1. **Capture.** The shutter saves the camera's photo and 8 RAW frames in a row. The camera's photo is in the gallery from the start.
2. **Queue** (`Later`, `ImproveService`). "Now" starts by itself, "Later" waits for you. One photo at a time, on half the cores. It waits while you shoot or record, when the phone is hot, and below 15 % battery unless charging.
3. **Merge** (`merge`, in `jni/raw.cpp`). Takes the sharpest frame, aligns the others in tiles and averages them. What moved is left out.
4. **Develop** (`develop`). Corrects shading and defective pixels, builds the color and cleans noise by size of detail. Noise is measured in the photo itself and removed only where it would show.
5. **Lens** (`unwarp`). Straightens the ultrawide. The camera reports no distortion: it was fitted to its own photos.
6. **Color and light** (`matchColor`). Taken from the camera's photo, area by area. The RAW frames bring detail and less noise.
7. **Decision** (`compare`, `Taste`). The two are compared and one goes to the gallery. The other is kept for 30 days so you can switch.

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

## Neural networks: what was tried
[NAFNet](https://github.com/megvii-research/NAFNet) (width 32, trained to remove noise) with LiteRT 2.5.0, on 256x256 tiles. It is not part of the app.

| Where | Time per tile | Result |
|---|---|---|
| CPU | 677 ms | Correct |
| GPU, 32 bit | 131 ms | Same as the CPU |
| GPU, 16 bit | 69 ms | Invalid: the network overflows |

- A 12 MP photo takes about 300 tiles: close to 40 seconds on the GPU.
- On four photos with enough light, applied after our own developing, it left less grain but lost between two thirds and three quarters of the detail. That is why it is not used.
- It has not been tried at night, where there is more noise and it may pay off.
- The NPU does not work from the app yet. It was tried with ONNX Runtime 1.22 and QNN 2.33; the phone ships QNN 2.20.

## What could be trained
- **On the phone:** how strongly to clean and sharpen, from your choices, in the same way.
- **On a PC:** a small network for these sensors, from pairs of a single RAW frame and the merge of many. Bursts are kept when the diagnostic log is on.
