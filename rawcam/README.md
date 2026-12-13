# RawCam

Galaxy sensor. No Samsung AI grade. Clean iPhone-style photos.

RawCam is a native Android camera (Kotlin + Camera2) built for one job:
capture what the sensor actually sees, skip Samsung's processing, and grade
the result with a clean iPhone-style pipeline instead.

## What every shot saves

- **`.dng`** — true RAW (`RAW_SENSOR` stream written with `DngCreator`),
  untouched sensor data for editing in Lightroom etc., on lenses that expose RAW.
- **`.jpg`** — ready to post. Captured with Samsung-style processing switched
  off where Camera2 allows (`EDGE_MODE_OFF`, `NOISE_REDUCTION_MODE_OFF`,
  scene/beauty/HDR modes disabled), then graded on the GPU through the
  iPhone Pipeline shader:
  1. Edge-preserving 3×3 bilateral denoise
  2. Local-luma estimate
  3. Smart HDR-style local tone mapping (shadow lift + highlight roll-off)
  4. Skin-aware vibrance + warm-neutral color
  5. Clamped micro-contrast sharpening (no halos)

Both files land in **Pictures/RawCam** with matching names
(`RawCam_20261213_131500.dng` / `.jpg`).

## Interface

iPhone Camera-style chrome: black bars with letterboxed preview, flash /
controls chevron / resolution + RAW pills on top, zoom dots (.5 / 1× / 2 / 5) and a
SLO-MO · VIDEO · PHOTO · PORTRAIT · PANO mode carousel above the ring
shutter (only PHOTO is live; other modes toast "coming soon"), thumbnail
bottom-left, flip camera bottom-right, yellow tap-to-focus square with
drag-for-exposure. The chevron opens a tray with PRO, LOOK (pipeline
sliders), and a rule-of-thirds GRID toggle. The RAW pill toggles DNG
capture on/off. The resolution pill (iOS 48MP-style) shows the megapixels
the current session will actually capture — e.g. `50MP` — and toggles
full-sensor vs standard (binned) resolution; full is the default and the
choice persists. The status line always spells out lens, MP, and RAW
state, including when the HAL refused a full-res stream combo and RawCam
stepped down.

## Features

- **Full hardware resolution**: largest JPEG + RAW sizes each lens exposes,
  discovered via `getHighResolutionOutputSizes` and (API 31+) the
  maximum-resolution stream map — the 50MP-class sensor size Samsung hides
  from the standard map. If the HAL refuses the full-res stream combo,
  RawCam steps down (full JPG + standard RAW → standard both → JPG only)
  and says so; it never silently claims megapixels it didn't get. The GPU
  grade tiles at ~12MP per pass so 50MP frames don't OOM.
- Optical stabilization on where the lens has it; JPEG quality 100
- Lens selector: every back lens Camera2 exposes (including physical
  ultrawide/tele behind Samsung's logical multi-camera, forced via
  `OutputConfiguration.setPhysicalCameraId`) plus selfie
- RAW badge tells you honestly what the current lens supports:
  `RAW + JPG`, or `JPG ONLY · NO RAW ON THIS LENS`
- Tap-to-focus with AF/AE metering regions
- AUTO mode with EV compensation slider
- PRO mode: manual ISO, shutter, white balance (Kelvin), focus distance
  (where the lens exposes manual sensor control)
- LOOK panel: all six iPhone Pipeline sliders
  (denoise 0.50, shadow lift 0.35, highlight roll 0.40, vibrance 0.17,
  sharpness 0.28, warmth 0.055 by default), persisted between launches
- Last-photo thumbnail, tap to open in gallery
- Dark minimal UI, portrait, one-thumb shutter

## Build it (GitHub Actions — no Android Studio needed)

1. Create a new GitHub repo (public or private, no README needed).
2. Push this folder's contents to it:
   ```bash
   cd rawcam
   git init
   git add .
   git commit -m "RawCam v1"
   git branch -M main
   git remote add origin https://github.com/<you>/<repo>.git
   git push -u origin main
   ```
3. On GitHub, open **Actions → Build RawCam APK**. It runs on every push
   (or hit **Run workflow**).
4. When it's green, download the **rawcam-debug-apk** artifact and unzip it
   to get `app-debug.apk`.

## Install on the Galaxy

1. Copy `app-debug.apk` to the phone (or download it straight from GitHub
   on the phone).
2. Tap it. Android will ask to allow installs from that app
   (Settings → Install unknown apps) — allow it once.
3. Open RawCam, grant camera permission, shoot.

Debug APKs are signed with the standard debug key, so reinstalls over the
top keep working. This is sideloading — nothing goes near the Play Store.

## Honest v1 limits

- **Full-res RAW is not guaranteed by standard APIs.** Samsung can gate
  full-resolution RAW behind Expert RAW / vendor extensions; if the HAL
  only exposes the binned RAW size (or refuses the full-res combo), RawCam
  uses the largest size it can actually get and the pill/status line show
  the real number.
- **RAW depends on the lens.** Samsung exposes `RAW_SENSOR` on the main
  lens of most flagships; ultrawide/tele/selfie often don't. RawCam detects
  this per lens, falls back to clean JPEG only, and says so on the badge
  instead of pretending. Some lenses advertise RAW but refuse the
  preview+JPEG+RAW stream combination — RawCam retries JPEG-only and
  tells you.
- **The JPG is graded from the camera JPEG, not developed from the DNG.**
  The DNG is there for full-quality editing; the JPG starts from the
  least-processed JPEG Camera2 will hand over. A v2 could demosaic the
  RAW directly for the grade.
- **Preview is ungraded** (what you see is the sensor feed with processing
  off, so it can look flatter than the saved JPG — that's the point).
- **No video, no flash toggle, no burst, no pinch zoom** in v1. Lens
  buttons cover focal lengths; digital zoom would just crop the RAW.
- **Manual white balance** uses approximate Planckian gains; good enough
  for creative control, not colorimeter-grade.
- **Physical-lens forcing** uses the standard Camera2 mechanism; Samsung
  firmware quirks can still make a specific lens refuse. The fallback path
  keeps you shooting either way.
- Built and validated by inspection + CI compile; final proof is the first
  shoot on the actual phone. If a lens misbehaves, note the badge text and
  lens label — that's the diagnostic.

## Project layout

```
app/src/main/java/com/pablo/rawcam/
  MainActivity.kt        Camera2 engine, UI, capture, DNG/JPEG pairing
  PipelineProcessor.kt   iPhone Pipeline GLSL on an offscreen GLES 3.0 FBO
  PipelineSettings.kt    Six sliders, defaults, persistence
  MediaStoreSaver.kt     Pictures/RawCam via MediaStore
.github/workflows/build.yml   CI: JDK 17 + Gradle 8.7 -> debug APK artifact
```

Kotlin, single module, minSdk 29, target/compile SDK 34, AGP 8.5.2,
Kotlin 2.0.20. No third-party runtime dependencies beyond the Kotlin stdlib.
