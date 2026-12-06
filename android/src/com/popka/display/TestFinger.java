package com.popka.display;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;

/**
 * Палец для проверок: жест — событиями MotionEvent в тот же разбор касаний (Touch), шагом 8 мс, как у сенсора.
 * `adb input` умеет один палец и ~0,5 с на касание — ни двух пальцев, ни двойного касания им не сделать.
 *   tools/tablet finger dtap|rtap|scroll|drag X Y [DX DY МС]   (X, Y — пиксели экрана планшета)
 * Принимает только отправителя с правом DUMP — оно есть у adb, у приложений на планшете его нет.
 */
final class TestFinger extends BroadcastReceiver {
    static final String ACTION = "com.popka.display.FINGER";
    private final Touch touch;
    private final Handler h = new Handler(Looper.getMainLooper());

    TestFinger(Touch touch) { this.touch = touch; }

    void register(Context c) {
        IntentFilter filter = new IntentFilter(ACTION);
        // Android 13+ requires an explicit export policy for dynamically registered receivers.
        // Export is limited to callers holding DUMP (adb shell); ordinary apps cannot inject test events.
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            c.registerReceiver(this, filter, "android.permission.DUMP", h, Context.RECEIVER_EXPORTED);
        } else {
            c.registerReceiver(this, filter, "android.permission.DUMP", h);
        }
    }

    @Override public void onReceive(Context c, Intent i) {
        String g = i.getStringExtra("g");
        float x = i.getIntExtra("x", 1280), y = i.getIntExtra("y", 800);
        float dx = i.getIntExtra("dx", 0), dy = i.getIntExtra("dy", 300);
        int ms = i.getIntExtra("ms", 400);
        if (g == null) return;
        android.util.Log.i(VideoDecoder.TAG, "палец для проверок: " + g + " " + (int) x + "," + (int) y);
        long t0 = SystemClock.uptimeMillis() + 20;
        switch (g) {
            case "dtap":
                tap(t0, x, y);
                tap(t0 + 120, x + 3, y + 2);
                break;
            case "rtap":
                at(t0, MotionEvent.ACTION_DOWN, t0, new float[]{x - 40, y});
                at(t0 + 16, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), t0, new float[]{x - 40, y, x + 40, y});
                at(t0 + 80, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), t0, new float[]{x - 40, y, x + 40, y});
                at(t0 + 96, MotionEvent.ACTION_UP, t0, new float[]{x - 40, y});
                break;
            case "scroll": {
                at(t0, MotionEvent.ACTION_DOWN, t0, new float[]{x - 40, y});
                at(t0 + 8, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), t0, new float[]{x - 40, y, x + 40, y});
                int steps = Math.max(2, ms / 8);
                for (int k = 1; k <= steps; k++) {
                    float fx = dx * k / steps, fy = dy * k / steps;
                    at(t0 + 8 + k * 8L, MotionEvent.ACTION_MOVE, t0, new float[]{x - 40 + fx, y + fy, x + 40 + fx, y + fy});
                }
                long te = t0 + 16 + steps * 8L;
                at(te, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), t0, new float[]{x - 40 + dx, y + dy, x + 40 + dx, y + dy});
                at(te + 8, MotionEvent.ACTION_UP, t0, new float[]{x - 40 + dx, y + dy});
                break;
            }
            case "drag": {
                at(t0, MotionEvent.ACTION_DOWN, t0, new float[]{x, y});
                int steps = Math.max(2, ms / 8);
                for (int k = 1; k <= steps; k++) at(t0 + k * 8L, MotionEvent.ACTION_MOVE, t0, new float[]{x + dx * k / steps, y + dy * k / steps});
                at(t0 + (steps + 1) * 8L, MotionEvent.ACTION_UP, t0, new float[]{x + dx, y + dy});
                break;
            }
        }
    }

    private void tap(long t, float x, float y) {
        at(t, MotionEvent.ACTION_DOWN, t, new float[]{x, y});
        at(t + 40, MotionEvent.ACTION_UP, t, new float[]{x, y});
    }

    /** Событие в момент t (uptimeMillis): xy — пары координат пальцев. */
    private void at(long t, int action, long downTime, float[] xy) {
        h.postAtTime(() -> {
            int n = xy.length / 2;
            MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[n];
            MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[n];
            for (int i = 0; i < n; i++) {
                pp[i] = new MotionEvent.PointerProperties(); pp[i].id = i; pp[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                pc[i] = new MotionEvent.PointerCoords(); pc[i].x = xy[2 * i]; pc[i].y = xy[2 * i + 1]; pc[i].pressure = 1; pc[i].size = 1;
            }
            MotionEvent e = MotionEvent.obtain(downTime, t, action, n, pp, pc, 0, 0, 1, 1, 0, 0, 0, 0);
            touch.onTouch(e);
            e.recycle();
        }, t);
    }
}
