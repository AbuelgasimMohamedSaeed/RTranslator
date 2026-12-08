package nie.translator.rtranslator.live;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * A light guess of who is speaking, from the pitch of the voice (no model, almost no battery).
 * It tells apart voices that sound different (a man and a woman, a deep and a high voice).
 * Two people with very similar voices may get the same label: it is a helper, not a fingerprint.
 */
public final class SpeakerGuess {
    private static final int RATE = 16000;
    private static final float SAME_VOICE = 0.13f;   // within ~13% pitch = same person
    private static final int MAX_SPEAKERS = 4;

    private final ArrayList<float[]> voices = new ArrayList<>();   // {average pitch, pieces heard}

    /** Speaker number (1, 2, …) for this piece, or 0 when the pitch can't be read (noise, whisper). */
    public synchronized int assign(float[] audio) {
        float f0 = pitch(audio);
        if (f0 <= 0) return 0;
        int best = -1;
        float bestDist = Float.MAX_VALUE;
        for (int i = 0; i < voices.size(); i++) {
            float d = Math.abs((float) Math.log(f0 / voices.get(i)[0]));
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        if (best >= 0 && (bestDist < SAME_VOICE || voices.size() >= MAX_SPEAKERS)) {
            float[] v = voices.get(best);
            float n = Math.min(v[1], 8);                       // slowly follows the voice
            v[0] = (float) Math.exp((Math.log(v[0]) * n + Math.log(f0)) / (n + 1));
            v[1]++;
            return best + 1;
        }
        voices.add(new float[]{f0, 1});
        return voices.size();
    }

    public synchronized void reset() {
        voices.clear();
    }

    /**
     * Median pitch (Hz) of the voiced parts, by autocorrelation on 40 ms frames.
     * Looks at most at ~4 seconds of the piece to stay cheap. Returns 0 if not enough voiced frames.
     */
    static float pitch(float[] a) {
        final int frame = 640, hop = 800;                       // 40 ms frames, every 50 ms
        final int minLag = RATE / 400, maxLag = RATE / 70;      // voices between 70 and 400 Hz
        ArrayList<Float> found = new ArrayList<>();
        int frames = 0;
        for (int start = 0; start + frame + maxLag < a.length && frames < 80; start += hop, frames++) {
            double energy = 0;
            for (int i = start; i < start + frame; i++) energy += a[i] * a[i];
            if (energy / frame < 1e-5) continue;                // silence
            double[] corr = new double[maxLag + 2];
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
            if (bestCorr > 0.6 && bestLag > 0) found.add((float) RATE / bestLag);   // clearly voiced
        }
        if (found.size() < 5) return 0;
        Float[] f = found.toArray(new Float[0]);
        Arrays.sort(f);
        return f[f.length / 2];
    }
}
