package com.findmybike.finder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The whole parking pipeline, independent of Android, fed with sensor samples in time order
 * (live from the phone, or replayed from a recorded trip). Times are in seconds on one clock.
 *
 *   CHECK   accelerometer only: every 10 s window -> pedalling? (small decision tree)
 *           4 of the last 4 windows pedalling -> CONFIRM (3 of 4 started GPS for nothing on walks)
 *   CONFIRM GPS on: 10 s mean speed >= 10 km/h with good fixes -> RECORD
 *           (the 2-min wait restarts while pedalling continues, so walking to the bike
 *           before riding can't use it up); otherwise back to CHECK, 2 min cooldown
 *           (4 of 4 pedalling windows still trigger during the cooldown)
 *
 * Works with any accelerometer rate >= 20 Hz for the pedalling check; the parking pauses were
 * checked at 50-100 Hz (at 26 Hz one pin moved), so the service records at 100 Hz while riding.
 *   RECORD  every 10 s run the parking detector (v3) on what's recorded so far.
 *           Once a parking pause is followed by 2 min without riding -> PARKED -> listener, CHECK
 *
 * Detector v3 = pause detector v1 + push hop; same rules and thresholds as pause_detect.py /
 * pause_v3.py in the analysis. Plain Java so it can be tested off the phone.
 */
public final class ParkEngine {

    public enum State { CHECK, CONFIRM, RECORD }

    public static final class Fix {
        public final double t, lat, lon; public final float acc, kmh; public final long utcMs;
        public Fix(double t, double lat, double lon, float acc, float kmh, long utcMs) {
            this.t = t; this.lat = lat; this.lon = lon; this.acc = acc; this.kmh = kmh; this.utcMs = utcMs;
        }
    }

    public static final class Result {
        public double pauseStart, pauseEnd, detectedAt;
        public double lat, lon; public float accM;
        public boolean pushed;                 // push rule moved the pin
        public double altLat, altLon;          // first-stop pin when pushed (backup)
        public long utcMs;                     // wall time of the parking, if GPS gave it
        public boolean dataEnded;              // replay ended before the 2-min wait was over
        public List<Fix> pathAfter = new ArrayList<>();   // walk-away path, for the picture
        public Fix me;                         // last fix when detected
    }

    public interface Listener {
        void onState(State s, String msg);
        void onGpsNeeded(boolean on);
        void onParked(Result r);
        void onLog(double t, String msg);
    }

    // ---- parameters (from the analysis) ----
    static final double WIN = 10.0;                 // pedalling window, s
    static int FS = 50;                             // resample rate for the window features
    static int TRIGGER_OF4 = 4;
    static final double CONFIRM_TIMEOUT = 120, COOLDOWN = 120, PREBUFFER = 60, MAX_RECORD = 2 * 3600;
    static final double RIDE_KMH = 10, GOOD_ACC = 10;
    static final double QUIET = 1.0; static final int MIN_PAUSE = 4, WALK_S = 10;
    static final double STAY_S = 20, NO_RIDE_AFTER = 120;
    static final double HOP_WIN = 150, HOP_MIN_M = 40, HOP_MIN_S = 20, HOP_KMH = 3.5, HOP_ACC = 10;

    private final Listener L;
    private State state = State.CHECK;
    private boolean gpsOn = false;

    // pedalling windows
    private double w0 = Double.NaN;
    private final ArrayList<double[]> win = new ArrayList<>();     // {t, |a|}
    private final ArrayDeque4 history = new ArrayDeque4();
    // per-second movement energy (std of |a|): second -> {n, sum, sumsq}
    private final TreeMap<Long, double[]> secs = new TreeMap<>();
    private final ArrayList<Fix> fixes = new ArrayList<>();
    private double cooldownUntil = -1e18, triggerT, confirmStartT, confirmT, nextEval, now = -1e18;

    public ParkEngine(Listener l) { this.L = l; }
    public State state() { return state; }
    public boolean gpsWanted() { return gpsOn; }

    // ================= inputs =================

    public void onAccel(double t, float x, float y, float z) { onAccelMag(t, (float) Math.sqrt(x * x + y * y + z * z)); }

    public void onAccelMag(double t, float mag) {
        now = Math.max(now, t);
        long s = (long) Math.floor(t);
        double[] a = secs.get(s);
        if (a == null) { a = new double[3]; secs.put(s, a); }
        a[0]++; a[1] += mag; a[2] += (double) mag * mag;

        if (Double.isNaN(w0)) w0 = Math.floor(t);
        if (t >= w0 + WIN) {
            boolean contiguous = t < w0 + 2 * WIN;
            closeWindow();
            if (!contiguous) { history.clear(); w0 = Math.floor(t); } else w0 += WIN;
        }
        win.add(new double[]{t, mag});
        tick(t);
    }

    public void onGps(double t, double lat, double lon, float acc, float speedMps, long utcMs) {
        if (!gpsOn) return;
        now = Math.max(now, t);
        fixes.add(new Fix(t, lat, lon, acc, speedMps * 3.6f, utcMs));
        if (state == State.CONFIRM) {
            int n = 0; double sum = 0; ArrayList<Float> accs = new ArrayList<>();
            for (int i = fixes.size() - 1; i >= 0 && fixes.get(i).t > t - 10; i--) { n++; sum += fixes.get(i).kmh; accs.add(fixes.get(i).acc); }
            if (n >= 5 && sum / n >= RIDE_KMH && medianF(accs) <= GOOD_ACC) {
                confirmT = t; state = State.RECORD; nextEval = t + 10;
                log(t, String.format("ride confirmed (%.0f km/h) -> recording", sum / n));
                L.onState(state, "Riding, recording");
            }
        }
        tick(t);
    }

    /** End of a replayed recording: report a parking even if the 2-minute wait isn't over. */
    public Result finish() {
        if (state != State.RECORD) return null;
        Result r = detect(now, true);
        if (r != null) { r.dataEnded = true; parked(r); }
        return r;
    }

    // ================= state machine =================

    private void tick(double t) {
        switch (state) {
            case CHECK:
                trimBuffers(t);
                break;
            case CONFIRM:
                if (t - confirmStartT > CONFIRM_TIMEOUT) {
                    log(t, "no riding speed within 2 min of pedalling -> back to watching (2 min cooldown)");
                    setGps(false); state = State.CHECK; cooldownUntil = t + COOLDOWN;
                    L.onState(state, "Watching for pedalling");
                }
                break;
            case RECORD:
                if (t - triggerT > MAX_RECORD) {
                    log(t, "recording longer than 2 h without parking -> stopped");
                    reset(t); return;
                }
                if (t >= nextEval) {
                    nextEval = t + 10;
                    Result r = detect(t, false);
                    if (r != null) parked(r);
                }
                break;
        }
    }

    private void closeWindow() {
        if (win.size() < 20 * WIN) { win.clear(); return; }   // too few samples (sensor paused): skip window
        boolean ped = pedalling(win, w0);
        win.clear();
        history.push(ped);
        if (state == State.CONFIRM && history.count() >= TRIGGER_OF4) confirmStartT = now;   // still pedalling: keep waiting
        if (state == State.CHECK) {
            int n = history.count();
            L.onState(state, n > 0 ? "Pedalling? " + n + "/4" : "Watching for pedalling");
            if (n >= TRIGGER_OF4 && (now >= cooldownUntil || n == 4)) {   // 4 of 4 always triggers, even in the cooldown
                triggerT = w0 + WIN; confirmStartT = now; state = State.CONFIRM;
                log(now, "pedalling in " + n + " of the last 4 windows -> GPS on");
                setGps(true);
                L.onState(state, "Pedalling, checking speed with GPS");
            }
        }
    }

    private void parked(Result r) {
        log(now, String.format("PARKED: pause %.0f-%.0f s%s", r.pauseStart, r.pauseEnd, r.pushed ? " (pushed to a later stop)" : ""));
        L.onParked(r);
        reset(now);
    }

    private void reset(double t) {
        setGps(false); fixes.clear(); state = State.CHECK; history.clear();
        L.onState(state, "Watching for pedalling");
    }

    private void setGps(boolean on) { if (gpsOn != on) { gpsOn = on; L.onGpsNeeded(on); } }

    private void trimBuffers(double t) {
        long keepFrom = (long) Math.floor(t - PREBUFFER - 15);
        while (!secs.isEmpty() && secs.firstKey() < keepFrom) secs.pollFirstEntry();
    }

    private void log(double t, String m) { L.onLog(t, m); }

    // ================= pedalling check =================

    /** Same features and tree as trig_feat.py / trig_model.py (LOTO 0.91 balanced accuracy). */
    static boolean pedalling(List<double[]> s, double start) {
        int n = (int) (WIN * FS);
        double[] x = new double[n];
        int j = 0;
        for (int k = 0; k < n; k++) {                         // linear resample to 50 Hz
            double tt = start + k / (double) FS;
            while (j + 1 < s.size() && s.get(j + 1)[0] < tt) j++;
            double[] a = s.get(j), b = s.get(Math.min(j + 1, s.size() - 1));
            if (tt <= a[0] || b[0] <= a[0]) x[k] = (tt <= a[0]) ? a[1] : b[1];
            else if (tt >= b[0]) x[k] = b[1];
            else x[k] = a[1] + (b[1] - a[1]) * (tt - a[0]) / (b[0] - a[0]);
        }
        double mean = 0; for (double v : x) mean += v; mean /= n;
        double var = 0; for (int k = 0; k < n; k++) { x[k] -= mean; var += x[k] * x[k]; }
        double sd = Math.sqrt(var / n);
        // spectrum of the Hann-windowed signal
        double fpk = 0, best = -1, band = 0, tot = 0;
        for (int f = 1; f <= n / 2; f++) {
            double freq = f * (double) FS / n;
            if (freq < 0.5) continue;
            double re = 0, im = 0, w = 2 * Math.PI * f / n;
            for (int k = 0; k < n; k++) {
                double h = 0.5 - 0.5 * Math.cos(2 * Math.PI * k / (n - 1));
                re += x[k] * h * Math.cos(w * k); im -= x[k] * h * Math.sin(w * k);
            }
            double p = re * re + im * im;
            tot += p;
            if (freq <= 4) { band += p; if (p > best) { best = p; fpk = freq; } }
        }
        double lowshare = band / (tot + 1e-9);
        double[] ab = new double[n]; for (int k = 0; k < n; k++) ab[k] = Math.abs(x[k]);
        Arrays.sort(ab);
        double pos = 0.95 * (n - 1); int lo = (int) Math.floor(pos);
        double p95 = ab[lo] + (ab[Math.min(lo + 1, n - 1)] - ab[lo]) * (pos - lo);
        if (fpk <= 1.35 && p95 > 2.760226) return true;     // (the tree splits this on regularity, but both leaves say pedalling)
        if (fpk <= 1.35) return false;
        if (fpk <= 1.95) return lowshare > 0.708071;
        return sd > 1.089434;
    }

    // ================= parking detector (v3) =================

    private Result detect(double tNow, boolean atEnd) {
        double from = triggerT - PREBUFFER;
        // 1 s grid of movement energy
        ArrayList<Long> ts = new ArrayList<>(); ArrayList<Double> es = new ArrayList<>();
        for (Map.Entry<Long, double[]> e : secs.entrySet()) {
            if (e.getKey() < from || e.getKey() > tNow) continue;
            double[] a = e.getValue();
            double var = a[0] > 1 ? (a[2] - a[1] * a[1] / a[0]) / (a[0] - 1) : Double.NaN;
            ts.add(e.getKey()); es.add(var >= 0 ? Math.sqrt(var) : (Double.isNaN(var) ? Double.NaN : 0));
        }
        int n = ts.size();
        if (n < 10) return null;
        // per-second GPS speed / accuracy, then 10 s rolling mean (speed) and max (accuracy), >=5 values
        TreeMap<Long, double[]> gs = new TreeMap<>();
        for (Fix f : fixes) {
            long k = Math.round(f.t);
            double[] a = gs.get(k); if (a == null) { a = new double[3]; gs.put(k, a); }
            a[0]++; a[1] += f.kmh; a[2] += f.acc;
        }
        double[] v1 = new double[n], c1 = new double[n], v = new double[n], acc = new double[n];
        for (int i = 0; i < n; i++) {
            double[] a = gs.get(ts.get(i));
            v1[i] = a == null ? Double.NaN : a[1] / a[0]; c1[i] = a == null ? Double.NaN : a[2] / a[0];
        }
        for (int i = 0; i < n; i++) {
            int cnt = 0; double sum = 0, mx = Double.NaN;
            for (int k = Math.max(0, i - 9); k <= i; k++) {
                if (!Double.isNaN(v1[k])) { cnt++; sum += v1[k]; }
                if (!Double.isNaN(c1[k])) mx = Double.isNaN(mx) ? c1[k] : Math.max(mx, c1[k]);
            }
            v[i] = cnt >= 5 ? sum / cnt : Double.NaN;
            int cc = 0; for (int k = Math.max(0, i - 9); k <= i; k++) if (!Double.isNaN(c1[k])) cc++;
            acc[i] = cc >= 5 ? mx : Double.NaN;
        }
        // pauses
        boolean[] q = new boolean[n];
        for (int i = 0; i < n; i++) q[i] = es.get(i) < QUIET;
        for (int i = 1; i < n - 1; i++) if (!q[i] && q[i - 1] && q[i + 1]) q[i] = true;
        ArrayList<double[]> P = new ArrayList<>();
        for (int i = 0; i < n; ) {
            if (q[i]) { int j = i; while (j + 1 < n && q[j + 1]) j++; if (j - i + 1 >= MIN_PAUSE) P.add(new double[]{ts.get(i), ts.get(j) + 1}); i = j + 1; }
            else i++;
        }
        double lastRide = 0; boolean anyRide = false;
        for (int i = 0; i < n; i++) if (v[i] >= RIDE_KMH && acc[i] <= GOOD_ACC) { lastRide = ts.get(i); anyRide = true; }
        if (!anyRide) return null;

        double[] chosen = null;
        for (double[] p : P) {
            double a = p[0], b = p[1];
            if (a < lastRide) continue;
            int walk = 0; boolean rideLater = false;
            for (int i = 0; i < n; i++) {
                double t = ts.get(i);
                if (t >= b && t < b + 30 && es.get(i) > 2) walk++;
                if (t >= b && t < b + NO_RIDE_AFTER && v[i] >= RIDE_KMH && acc[i] <= GOOD_ACC) rideLater = true;
            }
            if ((walk >= WALK_S || b - a >= STAY_S) && !rideLater) { chosen = p; break; }
        }
        if (chosen == null) return null;
        if (!atEnd && !(chosen[1] + NO_RIDE_AFTER <= tNow && chosen[0] > confirmT)) return null;
        if (atEnd && chosen[0] <= confirmT) return null;

        Result r = new Result();
        double a = chosen[0], b = chosen[1];
        double[] first = spot(a, b);
        // push hop: walked >= 40 m at walking pace on good GPS, then stood still >= 20 s again
        while (true) {
            double[] nx = null;
            for (double[] p : P) if (p[0] >= b && p[0] <= b + HOP_WIN && p[1] - p[0] >= HOP_MIN_S) { nx = p; break; }
            if (nx == null) break;
            ArrayList<Float> kmh = new ArrayList<>(), ac = new ArrayList<>();
            for (Fix f : fixes) if (f.t >= b && f.t <= nx[0]) { kmh.add(f.kmh); ac.add(f.acc); }
            if (kmh.size() < 5) break;
            double moved = metres(spot(a, b), spot(nx[0], nx[1]));
            if (moved < HOP_MIN_M || medianF(kmh) < HOP_KMH || medianF(ac) > HOP_ACC) break;
            if (!atEnd && nx[1] + NO_RIDE_AFTER > tNow) return null;   // wait 2 min after the later stop too
            a = nx[0]; b = nx[1]; r.pushed = true;
        }
        double[] sp = spot(a, b);
        r.pauseStart = a; r.pauseEnd = b; r.detectedAt = tNow; r.lat = sp[0]; r.lon = sp[1];
        r.altLat = first[0]; r.altLon = first[1];
        ArrayList<Float> pa = new ArrayList<>();
        long utc = 0; double bestDt = 1e9;
        for (Fix f : fixes) {
            if (f.t >= a && f.t <= b) pa.add(f.acc);
            if (f.t >= a) r.pathAfter.add(f);
            if (f.utcMs > 0 && Math.abs(f.t - a) < bestDt) { bestDt = Math.abs(f.t - a); utc = f.utcMs - Math.round((f.t - a) * 1000); }
        }
        r.accM = pa.isEmpty() ? 10f : (float) medianF(pa);
        r.utcMs = utc;
        r.me = fixes.isEmpty() ? null : fixes.get(fixes.size() - 1);
        return r;
    }

    /** Median position of the fixes during [a, b]; otherwise like gps_at(): the 5 s before a, or the nearest fix. */
    private double[] spot(double a, double b) {
        ArrayList<Double> la = new ArrayList<>(), lo = new ArrayList<>();
        for (Fix f : fixes) if (f.t >= a && f.t <= b) { la.add(f.lat); lo.add(f.lon); }
        if (la.isEmpty()) for (Fix f : fixes) if (f.t >= a - 5 && f.t <= a + 1) { la.add(f.lat); lo.add(f.lon); }
        if (la.isEmpty() && !fixes.isEmpty()) {
            Fix best = fixes.get(0);
            for (Fix f : fixes) if (Math.abs(f.t - a) < Math.abs(best.t - a)) best = f;
            return new double[]{best.lat, best.lon};
        }
        if (la.isEmpty()) return new double[]{Double.NaN, Double.NaN};
        return new double[]{median(la), median(lo)};
    }

    /** Great-circle distance in metres between {lat, lon} pairs. */
    static double metres(double[] p, double[] q) {
        double R = 6371000, la1 = Math.toRadians(p[0]), la2 = Math.toRadians(q[0]);
        double dla = la2 - la1, dlo = Math.toRadians(q[1] - p[1]);
        double h = Math.sin(dla / 2) * Math.sin(dla / 2) + Math.cos(la1) * Math.cos(la2) * Math.sin(dlo / 2) * Math.sin(dlo / 2);
        return 2 * R * Math.asin(Math.sqrt(h));
    }

    static double median(List<Double> v) {
        Double[] a = v.toArray(new Double[0]); Arrays.sort(a); int m = a.length / 2;
        return a.length % 2 == 1 ? a[m] : (a[m - 1] + a[m]) / 2;
    }

    static double medianF(List<Float> v) {
        Float[] a = v.toArray(new Float[0]); Arrays.sort(a); int m = a.length / 2;
        return a.length == 0 ? Double.NaN : a.length % 2 == 1 ? a[m] : (a[m - 1] + a[m]) / 2.0;
    }

    /** Last 4 pedalling decisions. */
    private static final class ArrayDeque4 {
        private final boolean[] b = new boolean[4]; private int size = 0, head = 0;
        void push(boolean v) { b[head] = v; head = (head + 1) % 4; size = Math.min(4, size + 1); }
        int count() { int c = 0; for (int i = 0; i < size; i++) if (b[i]) c++; return c; }
        void clear() { size = 0; head = 0; }
    }
}
