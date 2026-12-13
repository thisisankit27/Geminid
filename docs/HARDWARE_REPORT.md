# Hardware report: the connected phone

Measured on 2026-12-13 over ADB and with the in-app Hardware Lab. Raw Lab output is saved on the phone at
`/sdcard/Android/data/com.geminid.hunter/files/lab/` (`exposure_probe.json`, `linearity_sweep.json`).

## Device

| | |
|---|---|
| Model reported by ADB | **moto g(60)**, codename `hanoip`. This is *not* a Moto G05. |
| SoC | Snapdragon 732G (`sm6150`) |
| Android | 12 (SDK 31), vendor build S2RI32.32-20-9-9-2 |
| Camera HAL | Qualcomm CHI, HAL3.5 |

The app reads every limit at runtime, so it also runs on a real G05 (Android 15). Run the Hardware Lab on that phone first; its sweep stores that phone's own limit.

## Cameras (Camera2)

| ID | Role | Notes |
|---|---|---|
| 0 | Rear main, 1x (used by the app) | Samsung S5KHM2, 108 MP quad-Bayer, 4000×3000 binned output, 6.03 mm f/1.9 |
| 1 | Front | |
| 3 | Rear ultrawide | 8 MP, 1.37 mm |
| 5, 6 | Aliases of the main sensor | |
| 2, 4 (hidden) | 2 MP depth, logical multi-camera | Not offered to apps |

## Camera 0 capabilities

| Property | Advertised by Camera2 | Measured |
|---|---|---|
| Hardware level | LEVEL_3 | |
| Capabilities | MANUAL_SENSOR, MANUAL_POST_PROCESSING, RAW, READ_SENSOR_SETTINGS, BURST_CAPTURE, YUV/PRIVATE reprocessing | |
| Exposure time | 30 µs – **0.250 s** | Light scales linearly up to **0.680 s**. Requests between 0.685 s and 0.841 s return a nearly black frame while metadata still claims the requested time. Requests above 0.841 s are clamped to 0.841 s (and are just as dark). |
| Max frame duration | 0.250 s | 0.841 s accepted |
| ISO | 100 – **1600** | Honoured exactly (metadata). ISO 3200 does not exist on this sensor. |
| Focus | 0 – 10 diopters, calibration **APPROXIMATE**, hyperfocal 0.2195 D | Requests of 0–0.22 D all report **0.2195 D**, the lens's far end. 0.3 D → 0.284 D, 1.0 D → 0.988 D |
| AE compensation | −2…+2 EV (1/6 steps) | Only acts in auto exposure; the app never uses auto exposure |
| AWB | Auto, presets, OFF with manual gains + colour matrix | |
| RAW | RAW_SENSOR 4000×3000 | |
| Outputs | JPEG / YUV up to 4000×3000 | |
| Vendor tag `com.lenovo.moto.sensor.info.exposureTimeRange` | 30 µs – **32 s** | Not reachable by a third-party app (see below) |

## Why there is no single 1–32 s exposure

The stock Motorola camera's 32 s shutter goes through a private path. The Lab tried every request-side mechanism the HAL publishes, at 2 s and 10 s, in four session configurations (no session parameters; `AE_TARGET_FPS_RANGE=[7,7]`; `com.lenovo.moto.clientapp.is_motcamera2=1`; both):

- public `SENSOR_EXPOSURE_TIME` / `SENSOR_FRAME_DURATION`
- `com.lenovo.moto.control.exp_pri` + `iso_pri` (AE on and off)
- `org.codeaurora.qcamera3.iso_exp_priority.*` exposure priority (AE on and off)
- `org.quic.camera.manualExposure.disableFPSLimits`
- all of the above together

In every case the sensor delivered at most 0.841 s, and frames requested at 10 s were no brighter than frames requested at 2 s. The Moto `exp_pri` result tag only echoes the requested value; it is not evidence.

Then a linearity sweep with a linear tone curve, bracketing every test frame with 0.25 s reference frames to cancel changes in room light, showed what is really usable:

| Requested | Light vs 0.25 s reference (expected) | Linearity |
|---|---|---|
| 400 ms | 1.76× (1.60×) | 1.10 |
| 500 ms | 2.15× (2.00×) | 1.08 |
| 600 ms | 2.72× (2.40×) | 1.13 |
| 650 ms | 2.92× (2.60×) | 1.12 |
| 670 ms | 3.02× (2.68×) | 1.13 |
| **680 ms** | **3.10× (2.72×)** | **1.14** |
| 685 ms | 0.00× | black |
| 700 ms | 0.00× | black |
| 800 ms | 0.38× | wrapped |
| 841 ms | 0.56× | wrapped |

The collapse at ~0.685 s fits the sensor's integration-time line counter overflowing (about 65 535 lines × ~10.5 µs). The app uses **0.66 s** as the longest sub-exposure.

## Consequence for the app

A longer exposure is built from back-to-back sub-frames of at most 0.66 s, combined in the app (sum, lighten or average). For example, 10 s = 16 × 0.625 s. The sensor streams continuously, so the gap between sub-frames is only the sensor's readout time. Every photo's EXIF and the capture log say exactly how it was made. The app never shows a stacked photo as a single exposure.

For meteors this is not a handicap. A meteor lasts about 0.1–1 s, so short sub-frames with almost no dead time catch it as well as one long frame would. The lighten blend keeps a meteor trail at full single-frame brightness, while summing would grow the sky background and its noise.
