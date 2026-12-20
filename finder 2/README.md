# FMB Finder — detect parking, then find your bike

The Find My Bike phone app. It notices when you ride, saves where you park, and guides you back:
an arrow to the spot, then a camera view that outlines the bikes and highlights yours.

## Build and run

1. Android Studio → **File → Open…** → this `finder` folder → **Trust Project**.
2. **Sync Now** (needs internet the first time: CameraX, MediaPipe, LiteRT, ML Kit).
3. Connect an Android phone (Android 10 or newer) → **▶ Run**.
   Allow location, camera and notifications.

All models are already in `app/src/main/assets/`:

| File | Used for |
| --- | --- |
| `yolov8n_seg.tflite` (13.8 MB) | Bike outlines in the camera view (YOLOv8n-seg, run with LiteRT) |
| `efficientdet_lite0_int8.tflite` | Bike boxes, fallback if the outline model is missing |
| `mobilenet_v3_small.tflite` | Image fingerprints for "is this my bike?" |
| `demo_trip.zip` | A recorded trip for the replay demo |

Stack: Kotlin + Java, AGP 9.4.1, compile/target SDK 37, minSdk 29, CameraX 1.6.2,
MediaPipe tasks-vision 0.10.33, LiteRT 2.1.0, ML Kit text-recognition 16.0.1.

## What it does

**1. Auto-detect parking** (switch on the home screen, `AutoParkService` + `ParkEngine`)
- *Sleep*: phone still for 2 min → only the hardware significant-motion sensor is armed.
- *Watch*: moving → accelerometer at 25 Hz in 20 s batches, no wake lock. A small decision tree
  checks 10 s windows for pedalling; 4 of 4 windows → GPS on.
- *Confirm*: ≥ 5 GPS fixes in 10 s, mean ≥ 10 km/h, median accuracy ≤ 10 m.
- *Record* (only during rides): wake lock, accelerometer 100 Hz, GPS 1 Hz.
- *Parked*: the v3 rules (lock-up pause + push hop) place the pin about 2 min after you walk away,
  then a notification with a drawn picture of the spot.
- `ParkEngine.java` gives the same pins as the Python analysis on all 27 recorded trips.

**2. Navigate back** (`MainActivity`, `ArrowView`)
- Arrow + distance from GPS and compass (rotation-vector sensor + magnetic declination), offline.
- Search radius = √(pin accuracy² + current accuracy²); inside it the arrow becomes rings.
- GPS signal chip (satellites used / in view), Google Maps export (directions, share, copy).

**3. Find your bike** (`ArActivity`, `OverlayView`, `YoloSeg`, `BikeMatcher`, `TextCue`)
- Every bike is outlined (YOLOv8n-seg), so bikes touching in a rack stay separate.
- **My bike** screen: name, the text printed on the bike (e.g. the brand), colour questions,
  2–12 photos from the camera or the gallery (tap your bike in each photo), saddle close-ups.
- Score per bike: image fingerprint of the bike alone (neighbours greyed out) + colour + saddle
  + text read on it (ML Kit). Coral **best match** = detection confidence ≥ 0.55 and a lead of
  ≥ 0.04 over the second-best bike. Named as yours only when your text is read on it.
- Tap a bike → "Yes, mine" adds that view as another reference photo.

**Pins by hand** for testing: *I parked here* (10 s GPS average), *Enter coordinates*, *Saved pins*.
**Replay demo**: runs `demo_trip.zip` through the detector to show a full detection indoors.

## Known limits
- Own-bike matching is a hint: ~64–70 % correct on a dense rack of similar black bikes.
- Idle battery drain (Sleep/Watch) not measured yet; full recording ≈ 9 %/hour.
- Compass can be 10–20° off near metal; camera view covers only about ±17°.
