<p align="center">
  <img src="icon-512.png" width="140" alt="M5C Hub icon"/>
</p>

<h1 align="center">M5C Hub</h1>

<p align="center"><b>Your phone becomes the brain of an AnkerMake M5C 3D printer.</b><br/>
Camera · AI failure detection · timelapses · slicing · remote control — all in one Android app.</p>

---

## What it does

| | |
|---|---|
| 📷 **Phone as printer camera** | Streams your phone's camera as a LAN webcam (MJPEG), with digital auto-framing that locks onto the build plate |
| 🌙 **Night mode** | Detects when the lights go out, turns on the flashlight and keeps watching |
| 🧠 **AI failure detection** | On-device neural network (no cloud) watches every print for spaghetti, blobs and failures — and can auto-stop the printer |
| ⏱️ **Timelapses** | One snapshot per layer, timed when the printhead is settled, assembled into MP4s automatically |
| 🖥️ **Embedded ankerctl** | A full ankerctl server runs *inside* the app via Chaquopy (Python) — monitor, control, upload and slice from anywhere |
| 🔪 **Built-in slicer** | CuraEngine bundled — slice STLs straight from Printables.com and send them to the printer |
| 🔄 **Self-updating** | Checks GitHub daily and updates itself (with rollback copy + print-safe deferral) |

## Install

1. Grab the latest APK from **[Releases](../../releases)** (or the auto-built `nightly`).
2. Open it and allow "Install unknown apps" when Android asks (first time only).
3. Run the ankerctl web login once (Settings → Cloud sign-in) and connect your M5C.

> **Requirements:** Android 10+, arm64 phone. Works fully offline after setup — the AI runs on-device.

## Camera → the world

The app exposes your phone camera to anything on your network:

```
GET /webcam        MJPEG stream (~15-25 fps, auto-framed)
GET /snapshot.jpg  single frame
GET /timelapses    list of finished timelapse videos
GET /timelapse/<n> stream a timelapse MP4
```

Other ankerctl instances (PC, laptop) can use the phone as their camera in
**Setup → Camera → external**, and their timelapse page will show videos stored
on the phone transparently.

## The AI model

A YOLOv8n detector (~3M params, 320px) trained on 1,100+ real frames from a
real M5C + public failure datasets, distilled from Obico's released failure
model. It runs on-device with ONNX Runtime and detects:

- `plate` — drives the auto-framing zoom
- `failure` — spaghetti / blob detection with auto-stop
- `dark_scene` — drives night mode

Night mode uses the flashlight + auto-exposure so the camera keeps watching
with the lights off.

## Building from source

```
git clone https://github.com/zaya11092-gif/m5chub
cd m5chub
gradle assembleDebug
```

Daily builds run on GitHub Actions → `nightly` release. The large failure-detection
model is fetched from the `bootstrap` release at build time.

## Credits

- [ankerctl](https://github.com/Django1982/ankermake-m5-protocol) — the AnkerMake protocol server this app embeds
- [Obico](https://github.com/ObicoServer/obico-server) — failure-detection model distilled for this camera angle
- [Ultralytics YOLOv8](https://github.com/ultralytics/ultralytics) — detection architecture
- [CuraEngine](https://github.com/Ultimaker/CuraEngine) — slicing engine

## Disclaimer

This is an unofficial community project. Not affiliated with AnkerMake/Eufy.
Use at your own risk — printing can fail, and so can software.
