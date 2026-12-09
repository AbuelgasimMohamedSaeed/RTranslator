package nie.translator.rtranslator.live;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import nie.translator.rtranslator.voice_translation.neural_networks.voice.Recorder;

/**
 * Five small bars that move with the sound the app hears: proof that it's catching the audio.
 * Flat and dim in silence, gold and lively when someone speaks.
 * Redraws ~25 times a second, only while listening and on screen (nothing in the background).
 */
public class SoundBars extends View {
    private static final int BARS = 5;
    private static final long FRAME_MS = 40;
    private static final float[] SHAPE = {0.55f, 0.85f, 1f, 0.75f, 0.5f};   // middle bars move most

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float[] heights = new float[BARS];
    private float level = 0;
    private boolean running = false;
    private long start = System.currentTimeMillis();

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            step();
            invalidate();
            postDelayed(this, FRAME_MS);
        }
    };

    public SoundBars(Context c) {
        super(c);
    }

    public SoundBars(Context c, AttributeSet a) {
        super(c, a);
    }

    /** Start moving (listening and visible). */
    public void start() {
        if (running) return;
        running = true;
        start = System.currentTimeMillis();
        removeCallbacks(tick);
        post(tick);
    }

    /** Stop and lie flat (paused, stopped, or the app is hidden). */
    public void stop() {
        running = false;
        removeCallbacks(tick);
        level = 0;
        for (int i = 0; i < BARS; i++) heights[i] = 0;
        invalidate();
    }

    private void step() {
        // loudness in decibels: -50 dB (quiet room) .. -8 dB (close voice) becomes 0..1
        float peak = Recorder.soundLevel();
        float db = peak > 0 ? (float) (20 * Math.log10(peak)) : -90f;
        float target = Math.max(0f, Math.min(1f, (db + 50f) / 42f));
        level += (target - level) * (target > level ? 0.6f : 0.18f);   // rise fast, fall gently
        float t = (System.currentTimeMillis() - start) / 1000f;
        for (int i = 0; i < BARS; i++) {
            float wobble = 0.65f + 0.35f * (float) Math.sin(t * (7.0 + i * 1.7) + i * 1.3);   // each bar its own rhythm
            float goal = level * SHAPE[i] * wobble;
            heights[i] += (goal - heights[i]) * 0.5f;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        float barW = w / (BARS * 2f - 1f);
        float minH = barW;   // a dot when silent
        boolean hearing = level > 0.08f;
        paint.setColor(hearing ? Ui.GOLD : 0xFF4A5470);
        for (int i = 0; i < BARS; i++) {
            float bh = minH + (h - minH) * heights[i];
            float x = i * barW * 2f;
            rect.set(x, (h - bh) / 2f, x + barW, (h + bh) / 2f);
            canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        running = false;
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }
}
