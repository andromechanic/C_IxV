# LensCam for vivo X200 FE

Camera app (CameraX) built around the X200 FE hardware: 50 MP main (Sony IMX921, 23 mm eq.), 50 MP 3x periscope (IMX882, 70 mm eq.), 8 MP fixed-focus ultrawide (15 mm eq.), 50 MP front, Dimensity 9300+.

## Features
- Lens chips detected from the phone itself (ultrawide / 1x / 2x / 3x / 10x). Works whether vivo exposes one logical camera or separate lens IDs.
- Photo: default binned ~12.5 MP (same as the stock app). "50MP" button appears only if the phone exposes a 50 MP JPEG size to apps; those shots are saved untouched.
- Look: iPhone (default, tames vivo's high saturation, lifted shadows, warm, light crispness) / Vivid / Original.
- Portrait: person cut-out + background blur, focal lengths 35 / 50 / 85 mm (default 50 mm).
- Video: 4K30, 4K60, 1080p30, 1080p60 (button top right), gyro EIS, audio, torch.
- Level line from the gravity sensor (turns yellow when flat).
- Tap to focus, drag up/down for exposure, pinch zoom.
- Long-press the flip button: Device report (every camera ID, focal length, sensor size, zoom range, max JPEG size, OIS, and sensors). Copy it and send it back to tune further.

## Get the APK (no PC setup)
1. Create a new empty repository on github.com and upload everything here (keep the .github folder).
2. Actions tab -> "Build APK" -> wait about 5-8 minutes.
3. Download the LensCam-apk artifact, extract app-debug.apk, install on the phone.

## Notes
- Look is applied when the photo is saved, so the live preview does not show it.
- Video is not color-graded.
- Stock-only features (Aura Light, Zeiss styles, vivo night/HDR pipeline, Pro RAW) are not available to third-party apps.
- If the build fails on `setTargetFrameRate`, remove that line in MainActivity.kt (4K60/1080p60 will then fall back to 30).
