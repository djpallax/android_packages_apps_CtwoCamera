# Train the network with your own photos

[En español](entrenar.es.md)

The network takes the noise out of the improved photos and runs on the phone's NPU. It is trained on a PC with RAW frames of the same camera, so it learns the noise of these sensors.

## What you need
- A Linux PC with an NVIDIA card. An RTX 3090 takes about 40 minutes.
- `g++`, `adb`, and Python 3 with `numpy`, `tinygrad` (tested with 0.15.0) and `nvidia-cuda-nvrtc-cu12`.
- About 200 MB per photo, on the phone and on the PC.

## 1. Collect photos
1. In the camera: Settings → turn on **Diagnostic log** and the improvement of photos.
2. Take the photos and improve them from "Photos to improve". The frames are copied only when a photo is improved.
3. Turn the log off when you finish: it takes a lot of room.

What to shoot:
- **How many:** the first network used about 20 scenes. More different scenes help more than many photos of one place.
- **Variety:** the three lenses, day and night, fine texture (stones, leaves, cloth), sky, plain walls and lights.
- **Steadiness:** rest the phone on something. If it moves, the frames do not align and the reference stays noisy.

## 2. Copy them to the PC
```bash
adb pull /sdcard/Android/data/org.lineageos.ctwo.camera/files/bursts bursts
```
These are your complete photos: do not publish them.

## 3. Prepare the data
Choose about 6 varied photos for validation. The network never sees them, which is why they can measure it. Name them by their folder:
```bash
mkdir net && cd net
```
```bash
bash PATH_TO_REPO/tools/net/prepare.sh ../bursts ID_1 ID_2 ID_3 ID_4 ID_5 ID_6
```
It makes `d/` (to train) and `v/` (to validate).

## 4. Train
```bash
DEV=CUDA python3 PATH_TO_REPO/tools/net/train.py 14000 net.safetensors
```
Every 500 steps it prints the noise left. The number goes up and down with the photos drawn: look at the trend. The network is saved every 2000 steps.

## 5. Measure
```bash
DEV=CUDA python3 PATH_TO_REPO/tools/net/validate.py net.safetensors
```
It uses real noise, from the photos set aside. Two numbers per photo:
- **Error left:** 1 is the same as doing nothing, 0 is perfect.
- **Bias:** how much it brightens or darkens. It should be close to 0 %.

Compare it with the network the app already has. If it is not better on your photos, keep the old one.

## 6. Put it in the camera
```bash
DEV=CUDA python3 PATH_TO_REPO/tools/net/pack.py net.safetensors PATH_TO_REPO/assets/clean.net
```
This turns the network into integers, which is what this NPU accepts. Then build and install the app. The first photo takes about a second more, while the phone prepares the network and keeps it.

## How it learns
1. Each burst is merged and halved in size. That leaves an almost clean picture, which is the right answer.
2. Noise is added with the model of the sensor, in different amounts.
3. The network guesses the noise that was added, and is corrected by each error.

It learns to remove noise, not to invent detail. It does not use your choices between the original and the improved photo: another part learns those, on the phone ([how photos are improved](improvement.md)).
