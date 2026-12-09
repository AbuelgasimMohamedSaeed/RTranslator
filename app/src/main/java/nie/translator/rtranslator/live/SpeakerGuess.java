package nie.translator.rtranslator.live;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * A light guess of who is speaking, from the voice itself (no model, almost no battery).
 * Each voice gets a small "voiceprint" of three things people hear as tone:
 *   pitch (how high or deep), brightness (how sharp or soft the voice sounds), and how much the pitch moves
 *   (calm and flat vs. lively).
 * Used per sentence part, so when someone cuts in mid-sentence, the line is split at the change.
 * Two people with very similar voices may still get the same number: it is a helper, not a fingerprint.
 */
public final class SpeakerGuess {
    private static final int RATE = 16000;
    private static final int MAX_SPEAKERS = 4;
    // how far apart two voiceprints can be and still be the same person (1.0 = one "step" on every measure)
    private static final float SAME_VOICE = 1.0f;
    // the size of one step: 12% pitch, 25% brightness, 35% pitch movement
    private static final float[] SCALE = {0.12f, 0.25f, 0.35f};
    private static final float[] WEIGHT = {1.0f, 0.8f, 0.35f};   // pitch tells most, movement least

    private final ArrayList<float[]> voices = new ArrayList<>();   // {logPitch, logBright, logMove, piecesHeard}
    private int last = 0;   // the speaker of the previous part: a tie goes to them (people rarely swap every second)

    /** Speaker number (1, 2, …) for this audio, or 0 when the voice can't be read (noise, music, whisper). */
    public synchronized int assign(float[] audio) {
        float[] v = voiceprint(audio, 0, audio.length);
        return v == null ? 0 : place(v);
    }

    /** Speaker for one part of the audio (from..to in samples). */
    public synchronized int assign(float[] audio, int from, int to) {
        float[] v = voiceprint(audio, Math.max(0, from), Math.min(audio.length, to));
        return v == null ? 0 : place(v);
    }

    private int place(float[] v) {
        int best = -1;
        float bestDist = Float.MAX_VALUE;
        for (int i = 0; i < voices.size(); i++) {
            float d = distance(v, voices.get(i));
            if (i + 1 == last) d *= 0.85f;   // a small lean towards whoever was just speaking
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        if (best >= 0 && (bestDist < SAME_VOICE || voices.size() >= MAX_SPEAKERS)) {
            float[] known = voices.get(best);
            float n = Math.min(known[3], 10);   // learns the voice, slowly
            for (int k = 0; k < 3; k++) known[k] = (known[k] * n + v[k]) / (n + 1);
            known[3]++;
            last = best + 1;
            return last;
        }
        voices.add(new float[]{v[0], v[1], v[2], 1});
        last = voices.size();
        return last;
    }

    private static float distance(float[] a, float[] b) {
        float sum = 0;
        for (int k = 0; k < 3; k++) {
            float d = (a[k] - b[k]) / SCALE[k];
            sum += WEIGHT[k] * d * d;
        }
        return (float) Math.sqrt(sum / (WEIGHT[0] + WEIGHT[1] + WEIGHT[2]) * 3);
    }

    public synchronized void reset() {
        voices.clear();
        last = 0;
    }

    /**
     * {log pitch, log brightness, log pitch movement} over the voiced 40 ms frames of a[from..to],
     * or null if fewer than 4 voiced frames (too short, or not speech). Looks at most at ~5 s to stay cheap.
     */
    static float[] voiceprint(float[] a, int from, int to) {
        final int frame = 640, hop = 640;                       // 40 ms frames
        final int minLag = RATE / 400, maxLag = RATE / 70;      // voices between 70 and 400 Hz
        ArrayList<Float> pitches = new ArrayList<>();
        double brightSum = 0;
        int frames = 0;
        double[] corr = new double[maxLag + 2];
        for (int start = from; start + frame + maxLag < to && frames < 125; start += hop, frames++) {
            double energy = 0, diff = 0;
            for (int i = start; i < start + frame; i++) {
                energy += a[i] * a[i];
                if (i > start) {
                    float d = a[i] - a[i - 1];
                    diff += d * d;
                }
            }
            if (energy / frame < 1e-5) continue;                // silence
            double bestCorr = 0;
            for (int lag = minLag; lag <= maxLag; lag++) {
                double c = 0, e2 = 0;
                for (int i = start; i < start + frame; i++) {
                    c += a[i] * a[i + lag];
                    e2 += a[i + lag] * a[i + lag];
                }
                corr[lag] = c / Math.sqrt(energy * e2 + 1e-12);
                if (corr[lag] > bestCorr) bestCorr = corr[lag];
            }
            // the first strong peak is the real pitch; later peaks at 2x, 3x the period are echoes of it
            int bestLag = 0;
            for (int lag = minLag + 1; lag < maxLag; lag++) {
                if (corr[lag] >= 0.9 * bestCorr && corr[lag] >= corr[lag - 1] && corr[lag] >= corr[lag + 1]) {
                    bestLag = lag;
                    break;
                }
            }
            if (bestCorr > 0.6 && bestLag > 0) {                // clearly voiced: count it
                pitches.add((float) RATE / bestLag);
                brightSum += Math.sqrt(diff / energy);          // sharper voices change faster sample to sample
            }
        }
        if (pitches.size() < 4) return null;
        Float[] p = pitches.toArray(new Float[0]);
        Arrays.sort(p);
        float median = p[p.length / 2];
        float spread = p[(int) (p.length * 0.8f)] / p[(int) (p.length * 0.2f)];   // how much the pitch moves
        float bright = (float) (brightSum / pitches.size());
        return new float[]{
                (float) Math.log(median),
                (float) Math.log(Math.max(bright, 1e-4)),
                (float) Math.log(Math.max(spread - 1f, 0.01f) + 1f)
        };
    }

    /** Median pitch in Hz, or 0 (kept for tests and simple uses). */
    static float pitch(float[] a) {
        float[] v = voiceprint(a, 0, a.length);
        return v == null ? 0 : (float) Math.exp(v[0]);
    }
}
