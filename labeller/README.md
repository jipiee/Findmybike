# FindMyBike Labeller

A small Android app for the **second phone**. The phone that records the sensors (FindMyBike Collector)
stays in your pocket the whole session; you tap labels on this one. That keeps the phone-handling spike
out of the sensor data.

Every tap is stamped with **GPS (satellite) time**. The collector stores GPS time too (`utc_ms` in
`gps.csv`), so `align_labels.py` can line the labels up with the recording even when the phone
clocks disagree (likely without mobile data).

## 1. Build it (Android Studio)

The app uses only the Android framework, with no libraries.

**Easiest way, if opening the folder gives Gradle errors:**
1. Android Studio → **New Project → Empty Views Activity** (not "Empty Activity", which is Compose).
   Name `FMB Labeller`, package `com.findmybike.labeller`, language Kotlin, **minimum SDK API 29**.
2. Replace `app/src/main/java/com/findmybike/labeller/MainActivity.kt` with the one in this folder.
3. Replace `app/src/main/AndroidManifest.xml` with the one in this folder.
4. Delete `app/src/main/res/layout/activity_main.xml` if the template made one (the app builds its screens in code).
5. Run on the second phone (USB debugging) or **Build → Build APK(s)** and install the APK.

**Or open this folder directly** (`FindMyBikeLabeller/`) as a project. It has no Gradle wrapper, so let
Android Studio create one or use its own Gradle. Accept any version upgrades it suggests.

On first start, allow **location** (needed for GPS time; nothing is sent anywhere).

## 2. Each session

1. **Before going out:** connect both phones to the same Wi-Fi for a minute (faster GPS fix, closer clocks).
2. **Outside:** start the collector on the recording phone, then open the labeller and wait for
   **"GPS time: OK"**.
3. Fill in the scenario, recording-phone placement, rider, bike and rack → **START SESSION**.
4. Press **SYNC (knock ×3)** and within 6 s knock the two phones firmly together 3 times
   (hold the recording phone in your hand for this, then put it back in the pocket).
5. Tap a state **the moment it starts**:

   | Button | Tap when |
   |---|---|
   | Riding | you start pedalling (also after unparking) |
   | Stopped on bike | you stop but stay on the bike (traffic light, waiting) |
   | Pushing bike | you get off and walk with the bike |
   | Stopped at bike (locking) | you stop next to the bike to lock it |
   | Left bike (walking away) | you walk away from the locked bike |
   | Back at bike (unlocking) | you return and start unlocking |
   | In vehicle | you get on a bus, car or train |

6. **Tapped late?** Press −3 s / −5 s / −10 s right after (moves the last tap back in time).
   **Wrong button?** Press *Undo last*, then tap the right one. **Anything odd?** *Note*.
7. Walk away for at least 2–3 minutes after parking. Then **END SESSION**, and stop the collector.

The files go to **Downloads/FindMyBikeLabels/session_…/** (`labels.csv`, `meta.json`, `sync_N.csv`).
Copy that folder next to the collector trips when you're back on Wi-Fi. If the app was closed during a
session, it resumes it on the next start; *Export all sessions to Downloads* re-saves everything.

## 3. Line labels up with the recordings

```bash
python3 align_labels.py --trips-dir path/to/trips --session path/to/session_2026-11-28_101455
```

It finds the trip that overlaps the session in GPS time, applies undo / shift, uses the SYNC knocks to
correct the timing to a few milliseconds, and writes into the session folder:

- `labels_aligned_<trip>.csv`: every tap with `t_s` (seconds since trip start) and `t_us` (collector clock)
- `segments_<trip>.csv`: state, start, end, duration, ready for training and testing the state model

It also prints how far the phone clocks were off and warns about taps it couldn't time well.

## Files

`labels.csv` (append-only; undo and shift are extra lines):
`index, elapsed_us, wall_ms, gps_utc_ms, gps_fix_age_s, label, ref_index, shift_s, lat, lon, acc_m, note`

`sync_N.csv`: the labeller's accelerometer for 6 s after SYNC: `elapsed_us, gps_utc_ms, ax, ay, az`
