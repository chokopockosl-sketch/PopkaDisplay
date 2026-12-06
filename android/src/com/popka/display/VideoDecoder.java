package com.popka.display;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Аппаратная распаковка HEVC (MediaCodec, декодер Qualcomm) прямо на поверхность экрана — без копий в память.
 * Вся работа с декодером — в одном своём потоке (обратные вызовы, подача, показ): ни одной общей блокировки с
 * другими потоками (урок прошлых проб — взаимная блокировка слушателя показа и потока связи, docs/TABLET.md).
 * Путь каждого кадра — цифрами в журнал раз в секунду: подача → распакован → показан на экране.
 */
final class VideoDecoder {
    static final String TAG = "PopkaDisplay";
    static volatile boolean QTI = true;   // ключи Qualcomm малой задержки — проверка: files/no-qti их выключает

    /** Как отдавать кадр экрану: NOW — с меткой «сейчас» (накопились — экран берёт свежий), PTS — с меткой кадра. */
    enum Release { NOW, PTS }

    /** Судьба кадров — приёмнику (зовётся из потока распаковщика). */
    interface Listener {
        void decoded(long ptsUs, long ns);    // распакован и отдан экрану
        void rendered(long ptsUs, long ns);   // показан (метка показа MediaCodec)
        void error();                         // распаковщик сломался
        long releaseAt(long ptsUs);           // когда отдать экрану (нс, System.nanoTime); 0 — сразу
    }

    private final HandlerThread thread = new HandlerThread("decoder", Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler handler;
    private final MediaCodec codec;
    private final Release release;
    private final Listener listener;
    private final ArrayDeque<Integer> freeInputs = new ArrayDeque<>();
    private final ArrayDeque<Frame> pending = new ArrayDeque<>();
    private final Path path = new Path();
    private boolean released;

    private static final class Frame {
        final byte[] data; final int len; final long pts, queuedAtNs; final boolean key;
        Frame(byte[] data, int len, long pts, boolean key, long queuedAtNs) {
            this.data = data; this.len = len; this.pts = pts; this.key = key; this.queuedAtNs = queuedAtNs;
        }
    }

    VideoDecoder(Surface surface, int width, int height, int fps, int operatingRate, Release release, Listener listener) throws Exception {
        this.release = release;
        this.listener = listener;
        thread.start();
        handler = new Handler(thread.getLooper());
        // MediaCodec берёт обработчик событий у потока, где создан: создаём в своём потоке с живым Looper
        final MediaCodec[] made = new MediaCodec[1];
        final Exception[] err = new Exception[1];
        final Object done = new Object();
        synchronized (done) {
            handler.post(() -> {
                try { made[0] = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC); } catch (Exception e) { err[0] = e; }
                synchronized (done) { done.notifyAll(); }
            });
            done.wait(3000);
        }
        if (made[0] == null) throw err[0] != null ? err[0] : new IllegalStateException("декодер не создан");
        codec = made[0];

        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 << 20);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);   // реального времени
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        if (operatingRate > 0) f.setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate);   // 120 на 2560×1600 драйвер не принимает
        if (QTI) {
            f.setInteger("vendor.qti-ext-dec-picture-order.enable", 1);
            f.setInteger("vendor.qti-ext-dec-low-latency.enable", 1);
        }
        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec c, int index) {
                freeInputs.add(index);
                drain();
            }
            @Override public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo info) {
                long now = System.nanoTime();
                path.decoded(info.presentationTimeUs, now);
                // по расписанию: метка — середина перед нужным обновлением экрана (SurfaceFlinger держит кадр до неё);
                // опоздал или расписания нет — «сейчас»
                long at = listener != null ? listener.releaseAt(info.presentationTimeUs) : 0;
                if (at > now && at - now < 200_000_000L) c.releaseOutputBuffer(index, at);
                else if (release == Release.NOW) c.releaseOutputBuffer(index, now);
                else c.releaseOutputBuffer(index, true);
                if (listener != null) listener.decoded(info.presentationTimeUs, now);
            }
            @Override public void onError(MediaCodec c, MediaCodec.CodecException e) {
                Log.w(TAG, "декодер: " + e.getDiagnosticInfo() + (e.isTransient() ? " (временно)" : ""));
                if (!e.isTransient() && listener != null) listener.error();
            }
            @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat format) { Log.i(TAG, "декодер: выход " + format); }
        }, handler);
        codec.setOnFrameRenderedListener((c, ptsUs, renderNs) -> {
            path.shown(ptsUs, renderNs);
            if (listener != null) listener.rendered(ptsUs, renderNs);
        }, handler);
        codec.configure(f, surface, null, 0);
        codec.start();
        Log.i(TAG, "декодер " + codec.getName() + ": " + width + "×" + height + ", " + fps + " к/с, скорость " + operatingRate + ", показ — " + release);
        handler.postDelayed(path::report, 1000);
    }

    /** Кадр (Annex B; опорный — с VPS/SPS/PPS) — из любого потока; data больше не трогать. */
    void submit(byte[] data, int len, long ptsUs, boolean key) {
        final long at = System.nanoTime();
        handler.post(() -> {
            path.queued(ptsUs, at);
            pending.add(new Frame(data, len, ptsUs, key, at));
            drain();
        });
    }

    private void drain() {
        while (!released && !freeInputs.isEmpty() && !pending.isEmpty()) {
            int index = freeInputs.poll();
            Frame fr = pending.poll();
            ByteBuffer b = codec.getInputBuffer(index);
            b.clear();
            b.put(fr.data, 0, fr.len);
            codec.queueInputBuffer(index, 0, fr.len, fr.pts, fr.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        }
    }

    void release() {
        handler.post(() -> {
            released = true;
            try { codec.stop(); } catch (Exception ignored) { }
            codec.release();
            thread.quitSafely();
        });
    }

    /** Путь кадров за секунду: подача → распакован → показан (метка показа декодера — System.nanoTime). */
    private final class Path {
        private static final int N = 512;
        private final long[] pts = new long[N], queued = new long[N], decoded = new long[N];
        private final double[] dec = new double[N], total = new double[N];
        private int nDec, nShown, nIn;
        private long lastShown;
        private final int[] steps = new int[4];   // шаги между показанными кадрами в обновлениях экрана: 1, 2, 3, 4+

        private int slot(long p) { return (int) Long.remainderUnsigned(p / 1000, N); }   // метки — мкс, шаг ≥ 1 мс

        void queued(long p, long t) { int s = slot(p); pts[s] = p; queued[s] = t; decoded[s] = 0; nIn++; }

        void decoded(long p, long t) {
            int s = slot(p);
            if (pts[s] != p) return;
            decoded[s] = t;
            if (nDec < N) dec[nDec++] = (t - queued[s]) / 1e6;
        }

        void shown(long p, long t) {
            if (lastShown != 0) {
                long k = Math.round((t - lastShown) / 16_666_667.0);
                if (k >= 1) steps[(int) Math.min(3, k - 1)]++;
            }
            lastShown = t;
            int s = slot(p);
            if (pts[s] != p || queued[s] == 0) return;
            if (nShown < N) total[nShown++] = (t - queued[s]) / 1e6;
        }

        void report() {
            if (released) return;
            if (nIn > 0) {
                Frame oldest = pending.peekFirst();
                int backlog = pending.size();
                long oldestMs = oldest == null ? 0 : Math.max(0, (System.nanoTime() - oldest.queuedAtNs) / 1_000_000L);
                Log.i(TAG, String.format("кадров %d/с; распаковка %s; подача → экран %s; показано %d; очередь декодера %d, старейший кадр %d мс; шаг показа 1/2/3/4+ обновления: %d/%d/%d/%d",
                        nIn, stat(dec, nDec), stat(total, nShown), nShown, backlog, oldestMs, steps[0], steps[1], steps[2], steps[3]));
                if (backlog >= 4 || oldestMs >= 100) Log.w(TAG, "видеодекодер отстаёт: очередь=" + backlog + ", старейший=" + oldestMs + " мс");
            }
            nIn = nDec = nShown = 0;
            java.util.Arrays.fill(steps, 0);
            handler.postDelayed(this::report, 1000);
        }

        private String stat(double[] v, int n) {
            if (n == 0) return "—";
            double[] s = Arrays.copyOf(v, n);
            Arrays.sort(s);
            return String.format("%.1f / 95%% %.1f мс", s[n / 2], s[Math.min(n - 1, (int) (n * 0.95))]);
        }
    }
}
