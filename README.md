# Ctwo Camera

Camera app for the Motorola Edge 50 Ultra (`ctwo`) on LineageOS 24. It talks to Camera2 directly, with no camera library in between. [En español](README.es.md)

## Modes
| Mode | What it does |
|---|---|
| Photo | JPEG from the camera, or **improved**: 8 RAW frames merged by our own engine, right away or when you say. [How it works](docs/improvement.md) |
| Night | 12 handheld or 16 steady RAW frames with long exposures, plus the merged DNG |
| Portrait | Live background blur |
| Pro | ISO, shutter, focus, color temperature, EV, RAW + JPEG, bracketing |
| Video | Up to 4K60, 4:3, 16:9, 20:9 or 1:1, HLG10, stabilization, pause. Changes lens while recording |
| Pro video | The same with manual controls and a flat profile, up to 240 fps at 1080p. The zoom stays in the cameras that have the chosen rate |
| Slow motion | 1080p and 720p, at 120 and 240 fps (120 on the front camera) |
| Time lapse | 5x to 300x |
| Panorama, light trails | Built from preview frames |
| Document | Finds the sheet, straightens it and removes shadows |

Also: QR and barcode reading, looks, grid, level, histogram, focus peaking, zebra, false color, timer, burst, and photo or video requests from other apps.

## Gestures
- Tap to focus and meter there, then slide up or down to change the brightness.
- Touch and hold to lock focus and exposure until the next tap.
- Slide over the lens buttons to open the zoom ruler.
- The outlined button at the top opens the aspect ratio (4:3, 16:9, 20:9, 1:1), the resolution and the frame rate.

## Building
Clone into `packages/apps/CtwoCamera` and add `CtwoCamera` to `PRODUCT_PACKAGES`.

4K60 and slow motion split the frame between two ISPs, so the ROM needs `libcamxifestriping.so` in `/vendor/lib64`.

## Tests on the PC
```
cd prueba
g++ -std=c++20 -O3 -march=native -I../jni -o prueba prueba.cpp ../jni/raw.cpp ../jni/image.cpp -lpthread && ./prueba
python3 ../tools/test_informe.py
```

## About this device
- The camera reports an identity `COLOR_CORRECTION_TRANSFORM`. The engine takes the color matrix from `SENSOR_FORWARD_MATRIX1/2`.
- `SENSOR_INFO_LENS_SHADING_APPLIED` is true, but the RAW frames are not corrected. The engine applies the shading map. Other RAW developers will show dark corners in the DNG files.
- High speed sessions need the preview and the recorder together from the start.
- The camera does not expose the 50 and 64 MP modes.
- The camera offers videos of up to 4624x3468, but the encoder stops at 8.8 MP per frame. The app only lists what both can do.
- The sensor needs about 0.6 ms between frames, so the longest exposure is 1/280 at 240 fps and 1/129 at 120 fps.
- On Auto, video records at 30 fps with the logical camera, which changes lens without a cut. At a fixed 24 or 60 the app opens the other camera itself: the picture stops for about half a second and the sound goes on.

## License
Apache 2.0. `libs/core-3.5.3.jar` is [ZXing](https://github.com/zxing/zxing), copyright 2007 ZXing Authors, also Apache 2.0.
