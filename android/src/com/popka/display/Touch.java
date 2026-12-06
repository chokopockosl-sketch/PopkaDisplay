package com.popka.display;

import android.os.SystemClock;
import android.view.MotionEvent;

/**
 * Касания планшета → мышь Mac (docs/TABLET.md, «Касания»). Жест разбирается здесь, Mac получает готовое (Receiver.touch):
 *
 *   коснуться и отпустить       — щелчок (второй быстро и рядом — на место первого: двойной щелчок)
 *   коснуться и повести         — хват: кнопка нажата в точке касания, ведёт палец, отпустил — отпущена
 *   два пальца повести          — прокрутка за пальцами (фазы, как у трекпада: начало, ход, конец)
 *   коснуться двумя и отпустить — правый щелчок
 *
 * Кнопку палец нажимает не сразу, а через 90 мс неподвижности или как только сдвинулся: второй палец за это время
 * делает прокрутку или правый щелчок, а не хват первым. Места — пиксели кадра (кадр во весь экран).
 */
final class Touch {
    interface Out { void touch(int kind, int phase, int x, int y, int dx, int dy); }
    interface FrameOut { void touch(Frame frame); }

    static final int MAX_POINTS = 10;
    static final int BEGAN = 0, MOVED = 1, STATIONARY = 2, ENDED = 3, CANCELLED = 4;

    /** One complete Android MotionEvent snapshot. Coordinates are video-frame pixels. */
    static final class Frame {
        final int count;
        final int[] ids, phases, xs, ys;
        final boolean hasEdge;

        Frame(int count, int[] ids, int[] phases, int[] xs, int[] ys, boolean hasEdge) {
            this.count = count;
            this.ids = ids; this.phases = phases; this.xs = xs; this.ys = ys;
            this.hasEdge = hasEdge;
        }
    }

    static final int DOWN = 2, DRAG = 3, UP = 4, CLICK = 5, RIGHT = 6, SCROLL = 7;
    private static final long HOLD_MS = 90, TAP2_MS = 400;
    private final Out out;
    private final FrameOut frameOut;
    private final int[] rawIds = new int[MAX_POINTS], rawXs = new int[MAX_POINTS], rawYs = new int[MAX_POINTS];
    private int rawCount;
    private long lastRawFrameAt;
    private final float slop;           // сколько пикселей палец может дрогнуть, не став «ведёт»
    private float scale = 1;            // пикселей экрана в пикселе кадра
    private enum State { IDLE, PENDING, DRAG, TWO, SCROLL, DONE }
    private State state = State.IDLE;
    private float x0, y0, cx, cy;       // где коснулся; середина двух пальцев
    private long downAt;
    private float lastTapX = -1, lastTapY = -1;
    private long lastTapAt;

    Touch(Out out, float slopPx) { this.out = out; this.frameOut = null; this.slop = slopPx; }
    Touch(FrameOut out, float slopPx) { this.out = null; this.frameOut = out; this.slop = slopPx; }

    void setScale(float s) { scale = s > 0 ? s : 1; }

    /** Из потока экрана. true — касание наше. */
    boolean onTouch(MotionEvent e) {
        if (frameOut != null) return onMultiTouch(e);
        int n = e.getPointerCount();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                state = State.PENDING;
                x0 = e.getX(); y0 = e.getY();
                downAt = e.getEventTime();
                // второе касание быстро и рядом — ровно на место первого (двойной щелчок не промахнётся)
                if (downAt - lastTapAt < TAP2_MS && Math.hypot(x0 - lastTapX, y0 - lastTapY) < slop * 4) { x0 = lastTapX; y0 = lastTapY; }
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (state == State.PENDING || state == State.TWO) {
                    state = State.TWO;
                    cx = mid(e, 0); cy = mid(e, 1);
                    x0 = cx; y0 = cy;
                } else if (state == State.DRAG) {
                    // хват уже идёт — второй палец не мешает
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (state == State.PENDING) {
                    boolean moved = Math.hypot(e.getX() - x0, e.getY() - y0) > slop;
                    if (moved || e.getEventTime() - downAt >= HOLD_MS) {
                        send(DOWN, 0, x0, y0, 0, 0);
                        state = State.DRAG;
                    }
                }
                if (state == State.DRAG) send(DRAG, 0, e.getX(), e.getY(), 0, 0);
                else if ((state == State.TWO || state == State.SCROLL) && n >= 2) {
                    float mx = mid(e, 0), my = mid(e, 1);
                    if (state == State.TWO && Math.hypot(mx - x0, my - y0) > slop) {
                        state = State.SCROLL;
                        cx = mx; cy = my;
                        send(SCROLL, 1, mx, my, 0, 0);
                    } else if (state == State.SCROLL) {
                        float dx = mx - cx, dy = my - cy;
                        int ix = Math.round(dx / scale), iy = Math.round(dy / scale);
                        if (ix != 0 || iy != 0) {
                            send(SCROLL, 2, mx, my, ix, iy);
                            cx += ix * scale; cy += iy * scale;
                        }
                    }
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (state == State.TWO) { send(RIGHT, 0, x0, y0, 0, 0); state = State.DONE; }
                else if (state == State.SCROLL) { send(SCROLL, 4, cx, cy, 0, 0); state = State.DONE; }
                return true;
            case MotionEvent.ACTION_UP:
                if (state == State.PENDING) {
                    send(CLICK, 0, x0, y0, 0, 0);
                    lastTapAt = e.getEventTime(); lastTapX = x0; lastTapY = y0;
                } else if (state == State.DRAG) {
                    send(UP, 0, e.getX(), e.getY(), 0, 0);
                    lastTapAt = 0;
                } else if (state == State.SCROLL) {
                    send(SCROLL, 4, cx, cy, 0, 0);
                }
                state = State.IDLE;
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (state == State.DRAG) send(UP, 0, e.getX(), e.getY(), 0, 0);
                if (state == State.SCROLL) send(SCROLL, 4, cx, cy, 0, 0);
                state = State.IDLE;
                return true;
        }
        return false;
    }

    /**
     * Raw multi-pointer mode: forward every active pointer in one compact snapshot.
     * Android pointer IDs remain stable across pointer-index reordering.
     */
    private boolean onMultiTouch(MotionEvent e) {
        final int action = e.getActionMasked();
        final int n = Math.min(e.getPointerCount(), MAX_POINTS);
        if (n <= 0) return false;
        final int actionIndex = Math.min(e.getActionIndex(), n - 1);
        boolean supported = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_POINTER_UP
                || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        if (!supported) return false;

        int[] ids = new int[n], phases = new int[n], xs = new int[n], ys = new int[n];
        boolean edge = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL;
        for (int i = 0; i < n; i++) {
            ids[i] = e.getPointerId(i) & 0xff;
            int phase = action == MotionEvent.ACTION_MOVE ? MOVED : STATIONARY;
            if (action == MotionEvent.ACTION_CANCEL) phase = CANCELLED;
            else if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) && i == actionIndex) phase = BEGAN;
            else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) && i == actionIndex) phase = ENDED;
            phases[i] = phase;
            xs[i] = Math.max(0, Math.min(65535, Math.round(e.getX(i) / scale)));
            ys[i] = Math.max(0, Math.min(65535, Math.round(e.getY(i) / scale)));
        }

        int cursorIndex = (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP) ? actionIndex : n - 1;
        x0 = xs[cursorIndex]; y0 = ys[cursorIndex];

        // Remember all still-down contacts for a low-rate state heartbeat. A lost
        // DOWN/MOVE packet can then be recovered even when the user holds still.
        rawCount = 0;
        for (int i = 0; i < n; i++) {
            if (phases[i] == ENDED || phases[i] == CANCELLED) continue;
            int o = rawCount++;
            rawIds[o] = ids[i]; rawXs[o] = xs[i]; rawYs[o] = ys[i];
        }
        lastRawFrameAt = SystemClock.uptimeMillis();
        frameOut.touch(new Frame(n, ids, phases, xs, ys, edge));
        return true;
    }

    /** Legacy gesture mode only. Raw multi-touch frames are sent directly from onTouch. */
    void tick() {
        if (frameOut != null) {
            long now = SystemClock.uptimeMillis();
            if (rawCount > 0 && now - lastRawFrameAt >= 100) {
                int[] ids = new int[rawCount], phases = new int[rawCount], xs = new int[rawCount], ys = new int[rawCount];
                for (int i = 0; i < rawCount; i++) {
                    ids[i] = rawIds[i]; phases[i] = STATIONARY; xs[i] = rawXs[i]; ys[i] = rawYs[i];
                }
                lastRawFrameAt = now;
                frameOut.touch(new Frame(rawCount, ids, phases, xs, ys, false));
            }
            return;
        }
        if (state == State.PENDING && SystemClock.uptimeMillis() - downAt >= HOLD_MS) {
            send(DOWN, 0, x0, y0, 0, 0);
            state = State.DRAG;
        }
    }

    boolean active() { return state != State.IDLE; }
    float lastX() { return x0; }
    float lastY() { return y0; }

    private static float mid(MotionEvent e, int axis) {
        float s = 0;
        int n = Math.min(2, e.getPointerCount());
        for (int i = 0; i < n; i++) s += axis == 0 ? e.getX(i) : e.getY(i);
        return s / n;
    }

    private void send(int kind, int phase, float x, float y, int dx, int dy) {
        out.touch(kind, phase, Math.round(x / scale), Math.round(y / scale), dx, dy);
    }
}
