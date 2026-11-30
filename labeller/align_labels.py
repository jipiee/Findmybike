#!/usr/bin/env python3
"""Line up FindMyBike Labeller sessions (second phone) with FindMyBike Collector trips.

Usage
  python3 align_labels.py --trip  path/to/trip_2026-11-28_101500(.zip)  --session path/to/session_2026-11-28_101455
  python3 align_labels.py --trips-dir path/to/folder_with_trips         --session path/to/session_...
  (with --trips-dir the trip that overlaps the session in GPS time is picked automatically)

How times are matched
  1. GPS time: both phones store satellite (GPS) time. Collector: gps.csv utc_ms next to t_us.
     Labeller: gps_utc_ms for every tap. Accurate to well under a second, whatever the phone clocks say.
  2. Taps made before the labeller had a GPS fix: its wall clock, corrected by the clock error
     measured on its own later taps. Only if no tap ever had GPS time: the two phones' wall
     clocks (start_wall_ms in meta.json), which can be seconds off without mobile data -> warning.
  3. Knock sync (optional, most exact): each SYNC recording on the labeller holds knocks that
     also appear in the collector's accel.csv. The best match corrects all GPS-based times.

Output (written next to the session):
  labels_aligned_<trip>.csv   one row per tap after undo/shift: label, t_s since trip start, t_us collector clock
  segments_<trip>.csv         state segments (state, start_s, end_s) for training/testing the state model
"""
import argparse, io, json, os, sys, zipfile
import numpy as np
import pandas as pd

STATES = ["riding", "stopped_on_bike", "pushing", "stopped_at_bike", "left_bike", "back_at_bike", "in_vehicle"]
KNOCK = 8.0          # m/s^2 above gravity that counts as a knock
MATCH_TOL_MS = 60    # knock pairs within this after the shift count as a match


# ---------------- loading ----------------
class Trip:
    def __init__(self, path):
        self.path = path
        if path.endswith(".zip"):
            z = zipfile.ZipFile(path)
            names = z.namelist()
            def read(fn):
                hit = [n for n in names if n.endswith("/" + fn) or n == fn]
                if not hit: raise FileNotFoundError(fn)
                return z.read(hit[0])
        else:
            def read(fn):
                for root, _, files in os.walk(path):
                    if fn in files:
                        return open(os.path.join(root, fn), "rb").read()
                raise FileNotFoundError(fn)
        self.meta = json.loads(read("meta.json"))
        self.id = self.meta.get("trip_id", os.path.basename(path))
        self.gps = pd.read_csv(io.BytesIO(read("gps.csv")))
        self._read = read
        self._acc = None
        self.t0_ms = self.meta["start_elapsed_us"] / 1000.0
        end = self.meta.get("end_elapsed_us")
        self.dur_s = (end / 1000.0 - self.t0_ms) / 1000 if end else (self.gps.t_us.max() / 1000 - self.t0_ms) / 1000
        d = self.gps.utc_ms - self.gps.t_us / 1000.0          # GPS time minus elapsed clock, per fix
        self.offset_ms = float(np.median(d)) if len(d) else None
        self.offset_spread_ms = float(d.quantile(0.9) - d.quantile(0.1)) if len(d) > 5 else None

    @property
    def acc(self):
        if self._acc is None:
            self._acc = pd.read_csv(io.BytesIO(self._read("accel.csv")))
        return self._acc

    def gps_span(self):
        """Trip start/end in GPS time (ms)."""
        if self.offset_ms is None: return None
        return self.t0_ms + self.offset_ms, self.t0_ms + self.offset_ms + self.dur_s * 1000


def load_session(path):
    lab = pd.read_csv(os.path.join(path, "labels.csv"))
    syncs = sorted(f for f in os.listdir(path) if f.startswith("sync_") and f.endswith(".csv"))
    setup = {}
    for fn in ("meta.json", "setup.json"):
        p = os.path.join(path, fn)
        if os.path.exists(p):
            j = json.load(open(p)); setup = j.get("setup", j); break
    return lab, [os.path.join(path, s) for s in syncs], setup


# ---------------- labels: apply undo / shift ----------------
def clean_events(lab):
    ev = lab.copy()
    ev["drop"] = False
    for r in ev[ev.label == "undo"].itertuples():
        ev.loc[ev["index"] == int(r.ref_index), "drop"] = True
    for r in ev[ev.label == "shift"].itertuples():
        k = ev["index"] == int(r.ref_index)
        ev.loc[k, "elapsed_us"] = ev.loc[k, "elapsed_us"] + r.shift_s * 1e6
        ev.loc[k, "wall_ms"] = ev.loc[k, "wall_ms"] + r.shift_s * 1e3
        ev.loc[k, "gps_utc_ms"] = ev.loc[k, "gps_utc_ms"] + r.shift_s * 1e3
    keep = ev.label.isin(STATES + ["note", "sync", "session_start", "session_end", "session_resumed"])
    return ev[keep & ~ev["drop"]].drop(columns="drop").reset_index(drop=True)


# ---------------- time mapping ----------------
def to_trip_ms(ev, trip, max_fix_age_s=900):
    """Collector elapsed time (ms) for each event, plus the method used."""
    # The labeller's own clock error, measured on taps that had GPS time: lets taps made before
    # the first fix be corrected too (its wall clock drifts only milliseconds within a session).
    g = ev.dropna(subset=["gps_utc_ms"])
    skew = float(np.median(g.wall_ms - g.gps_utc_ms)) if len(g) else None
    out, how = [], []
    for r in ev.itertuples():
        if pd.notna(r.gps_utc_ms) and trip.offset_ms is not None and (pd.isna(r.gps_fix_age_s) or r.gps_fix_age_s <= max_fix_age_s):
            out.append(r.gps_utc_ms - trip.offset_ms); how.append("gps")
        elif skew is not None and trip.offset_ms is not None:
            out.append(r.wall_ms - skew - trip.offset_ms); how.append("gps_via_clock")
        else:
            out.append(trip.t0_ms + (r.wall_ms - trip.meta["start_wall_ms"])); how.append("wall_clock")
    return np.array(out, float), how


def peaks(t_ms, amag, thr=KNOCK, gap_ms=150):
    idx = np.where(np.abs(amag - 9.81) > thr)[0]
    out = []
    for i in idx:
        if out and t_ms[i] - out[-1][0] < gap_ms:
            if amag[i] > out[-1][1]: out[-1] = (t_ms[i], amag[i])
        else:
            out.append((t_ms[i], amag[i]))
    return np.array([p[0] for p in out])


def knock_correction(sync_path, trip):
    """Extra shift (ms) to add to GPS-based times, from one SYNC recording. None if no clear match."""
    s = pd.read_csv(sync_path).dropna(subset=["gps_utc_ms"])
    if len(s) < 50 or trip.offset_ms is None: return None, "no GPS time in sync file"
    am = np.sqrt(s.ax ** 2 + s.ay ** 2 + s.az ** 2).values
    lk = peaks(s.gps_utc_ms.values - trip.offset_ms, am)          # labeller knocks, collector clock
    if len(lk) < 2: return None, f"only {len(lk)} knock(s) on the labeller"
    a = trip.acc
    w = (a.t_us / 1000 > lk[0] - 5000) & (a.t_us / 1000 < lk[-1] + 5000)
    aw = a[w]
    if len(aw) < 50: return None, "collector has no accelerometer data at that time"
    ck = peaks(aw.t_us.values / 1000.0, np.sqrt(aw.ax ** 2 + aw.ay ** 2 + aw.az ** 2).values)
    if len(ck) < 2: return None, f"only {len(ck)} knock(s) on the collector"
    best = (0, None)
    for c in ck:                                                    # try pairing first labeller knock with each collector knock
        d = c - lk[0]
        m = [np.min(np.abs(ck - (x + d))) for x in lk]
        n = int(np.sum(np.array(m) <= MATCH_TOL_MS))
        if n > best[0]:
            diffs = [ck[np.argmin(np.abs(ck - (x + d)))] - x for x, mm in zip(lk, m) if mm <= MATCH_TOL_MS]
            best = (n, float(np.median(diffs)))
    if best[0] >= 2 and abs(best[1]) < 3000:
        return best[1], f"{best[0]}/{len(lk)} knocks matched"
    return None, "knock patterns did not match"


# ---------------- main ----------------
def pick_trip(trips_dir, lab):
    g = lab.gps_utc_ms.dropna()
    if not len(g): sys.exit("Session has no GPS time; pass --trip explicitly.")
    lo, hi = g.min(), g.max()
    best, best_ov = None, 0
    for fn in sorted(os.listdir(trips_dir)):
        if not fn.startswith("trip_"): continue
        p = os.path.join(trips_dir, fn)
        if fn.endswith(".zip") and os.path.isdir(p[:-4]): continue       # prefer the unzipped copy
        try: tr = Trip(p)
        except Exception: continue
        span = tr.gps_span()
        if not span: continue
        ov = min(hi, span[1]) - max(lo, span[0])
        if ov > best_ov: best, best_ov = tr, ov
    if best is None: sys.exit("No trip overlaps this session in GPS time.")
    return best


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--session", required=True)
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--trip"); g.add_argument("--trips-dir")
    a = ap.parse_args()

    lab, syncs, setup = load_session(a.session)
    trip = Trip(a.trip) if a.trip else pick_trip(a.trips_dir, lab)
    print(f"Trip    {trip.id}  ({trip.dur_s:.0f} s)")
    print(f"Session {os.path.basename(os.path.normpath(a.session))}  scenario={setup.get('scenario', '?')}  "
          f"placement={setup.get('recording_phone_placement', '?')}")
    if trip.offset_ms is None: print("WARNING: trip has no GPS fixes; only wall-clock matching is possible")
    elif trip.offset_spread_ms and trip.offset_spread_ms > 1500:
        print(f"WARNING: collector GPS-time offset varies by {trip.offset_spread_ms:.0f} ms across the trip")

    ev = clean_events(lab)
    t_ms, how = to_trip_ms(ev, trip)

    # wall clock vs GPS: how far off were the phone clocks?
    both = ev.gps_utc_ms.notna().values
    if both.any():
        wall_based = trip.t0_ms + (ev.wall_ms.values[both] - trip.meta["start_wall_ms"])
        print(f"Phone clocks differ from GPS time by {np.median(wall_based - t_ms[both]) / 1000:+.1f} s "
              f"(this is what wall-clock matching would get wrong)")

    corr = []
    for sp in syncs:
        c, msg = knock_correction(sp, trip)
        print(f"Sync {os.path.basename(sp)}: " + (f"correction {c:+.0f} ms ({msg})" if c is not None else msg))
        if c is not None: corr.append(c)
    if corr:
        c = float(np.median(corr))
        gpsish = np.isin(np.array(how), ["gps", "gps_via_clock"])
        t_ms = np.where(gpsish, t_ms + c, t_ms)
        how = [h + "+knock" if h in ("gps", "gps_via_clock") else h for h in how]

    t_s = (t_ms - trip.t0_ms) / 1000.0
    out = pd.DataFrame({"label": ev.label, "t_s": np.round(t_s, 3), "t_us": np.round(t_ms * 1000).astype("int64"),
                        "method": how, "lat": ev.lat, "lon": ev.lon, "note": ev.note})
    n_via = sum(h.startswith("gps_via_clock") for h in how)
    if n_via: print(f"Note: {n_via} tap(s) had no GPS time yet; corrected with the labeller's own measured clock error")
    n_wall = sum(h == "wall_clock" for h in how)
    if n_wall: print(f"WARNING: {n_wall} tap(s) matched by wall clocks only (can be seconds off)")
    outside = out[(out.label.isin(STATES)) & ((out.t_s < -5) | (out.t_s > trip.dur_s + 5))]
    if len(outside): print(f"WARNING: {len(outside)} state tap(s) fall outside the trip — wrong trip or session?")

    st = out[out.label.isin(STATES)].sort_values("t_s").reset_index(drop=True)
    seg = pd.DataFrame({"state": st.label, "start_s": st.t_s,
                        "end_s": list(st.t_s.iloc[1:]) + [round(trip.dur_s, 3)]})
    seg["dur_s"] = (seg.end_s - seg.start_s).round(1)

    base = os.path.normpath(a.session)
    out.to_csv(os.path.join(base, f"labels_aligned_{trip.id}.csv"), index=False)
    seg.to_csv(os.path.join(base, f"segments_{trip.id}.csv"), index=False)
    print("\nState segments (seconds since trip start):")
    print(seg.to_string(index=False))
    print(f"\nWrote labels_aligned_{trip.id}.csv and segments_{trip.id}.csv in {base}")


if __name__ == "__main__":
    main()
