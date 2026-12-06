package com.popka.display;

import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Приёмник PopkaDisplay на планшете — то же, что popka-rx на Pi (pi/rx/main.cpp), по тому же протоколу
 * (docs/PROTOCOL.md), только ключи P-256 (версия 3). Всё — в одном своём потоке: приём пакетов, рукопожатие и
 * сопряжение, сборка кадров из пакетов, дозапрос недостающего (NACK), кадры в распаковщик строго по порядку,
 * восстановление после потери, отчёт Mac о каждом кадре, курсор и его формы, обои. События распаковщика приходят
 * очередью и разбираются здесь же — общих блокировок нет.
 */
final class Receiver extends Thread implements UsbLink.Sink {
    static final String TAG = VideoDecoder.TAG;
    static final int MAGIC = 0x53444B50, PORT = 47200, PAYLOAD = 1200, VERSION = 3, SEAL = 24, L = Keys.LEN;
    static final int VIDEO = 1, HELLO = 2, MODE = 3, PING = 4, PONG = 5, RECOVER = 6, REPORT = 7, BYE = 8, NACK = 9,
            CURSOR = 10, SHAPE = 11, SHAPE_NEED = 12, PAIR_START = 14, PAIR_COMMIT = 15, PAIR_KEY = 16,
            PAIR_REVEAL = 17, PAIR_CONFIRM = 18, PAIR_DONE = 19, PAIR_ABORT = 20, BRIGHTNESS = 21, WALL = 25,
            WALL_ACK = 26, IDLE = 27, TOUCH = 28, DEVICE = 29, VIEW = 33,
            MOVIE_OPEN = 34, MOVIE_TIME = 35, MOVIE_STOP = 36, MOVIE_STATE = 37,   // видео на экран (docs/VIDEO.md)
            BATTERY = 43, FAST_HELLO = 44, FAST_ACK = 45, FAST_TOUCH = 46;   // отдельный быстрый канал касаний
    static final int F_KEY = 1, F_REFRESH = 2, F_RETX = 4;
    static final int SHOWN = 1, REPLACED = 2, LOST = 3, WAIT_RECOVER = 4, DECODE_ERROR = 5;
    static final long MS = 1_000_000L;
    private static final int RING = 64, NACK_TRIES = 3;
    private static final long PAIR_TTL = 120_000 * MS;

    /** Что показать — зовётся из потока приёмника. */
    interface Ui {
        void showIdle();                                           // Mac нет
        void showPairing(String mac, String code, int secondsLeft);
        void showPaired(String mac);
        void showVideo();                                          // сеанс: картинка пойдёт
        void banner(boolean silent);                               // Mac молчит дольше секунды
        void cursor(int x, int y, boolean visible, int shape);     // горячая точка — пиксели кадра
        void shape(int id, int w, int h, int hotX, int hotY, byte[] bgra);   // BGRA, альфа умножена
        boolean hasShape(int id);
        VideoDecoder decoder();                                    // нынешний распаковщик (null — экрана нет)
        void decoderBroken();                                      // распаковщик сломался — пересоздать
        void firstFrame();                                         // первый кадр сеанса на экране
        void wallpaper();                                          // пришли новые обои (files/wall.hevc)
        void idle(boolean dim, int percent, int delay);            // без трансляции: приглушить до % или выключить через с
        int brightness(int percent);                               // яркость экрана, %: поставить и запомнить (-1 — только узнать); ответ — нынешняя
        String serial();                                           // серийный номер планшета (его видит Mac на USB); "" — не узнать
        int battery();                                             // заряд: % (-1 — не узнать) | состояние << 8 | питание << 16
        void autoRotate(boolean on);                               // поворачиваться по датчику (настройка на Mac; помнить)
        // видео на экран (docs/VIDEO.md): в момент at (System.nanoTime) слышен кадр mediaUs, rate — тысячные
        void movieOpen(int sid, String url, long mediaUs, int rate, long at);
        void movieTime(int sid, long mediaUs, int rate, long at);
        void movieStop(int sid);
    }

    /** Экран планшета — для Mode. */
    static final class Screen {
        int width, height, mmW, mmH; long refreshUhz; String name;
    }

    private final Ui ui;
    private final Screen screen;
    private final File dir;
    private final KeyPair me;
    private final byte[] mePub;
    private final Keys.Paired paired;
    private volatile boolean stopping;
    private DatagramChannel ch;
    private Selector sel;
    private final byte[] in = new byte[2048], plain = new byte[2048], out = new byte[2048];
    private final ByteBuffer inBuf = ByteBuffer.wrap(in);

    // связь и сеанс
    private SocketAddress mac;   // куда отвечать: откуда пришёл последний расшифрованный пакет Mac (Wi-Fi или провод)
    private volatile UsbLink usb;
    private static final class UsbPacket { final byte[] b; final long t; UsbPacket(byte[] b, long t) { this.b = b; this.t = t; } }
    private final ConcurrentLinkedQueue<UsbPacket> usbIn = new ConcurrentLinkedQueue<>();
    private long usbRx0, usbTx0, usbWaitMax, usbWaitSum; private int usbWaitN;
    private boolean haveSession, synced, needRecover = true, needKey = true, haveNewest, brightnessDue;
    private int session, next, newest;
    private long lastRecover, newestAt, lastFromMac, sessionStart;
    private boolean bannerOn;
    private VideoDecoder decoderSeen;

    // рукопожатие нынешнего Hello
    private boolean hsValid, hsOk, hsInputOnly;
    private int hsSession;
    private final byte[] hsMacS = new byte[L], hsMacE = new byte[L];
    private KeyPair hsE;
    private String hsName = "Mac";
    private Keys.Aead rxA, txA;
    private long txCounter;
    private boolean secure;
    // Separate authenticated low-latency channel for touch snapshots.
    private Keys.Aead fastRxA, fastTxA;
    private long fastTxCounter;
    private SocketAddress fastMac;
    private final byte[] fastPlain = new byte[256], fastOut = new byte[256];

    // сопряжение: код на экране планшета, человек вводит его на Mac
    private boolean pairOn, pairRevealed;
    private int pairSession, pairFails, pairShownSec = -1;
    private final byte[] pairMacS = new byte[L], pairMacE = new byte[L];
    private byte[] pairCommit, pairConfirm;
    private KeyPair pairE;
    private String pairName = "Mac", pairCode = "";
    private long pairStarted, pairedAt;

    // кадры
    private static final class Slot {
        int frame = -1, cnt, got, size, nacks, maxIdx;
        boolean used, key, refresh, done;
        long first, last, complete, lastNack, capture;   // capture — когда macOS показала бы кадр (часы Mac)
        byte[] buf = new byte[0];
        boolean[] have = new boolean[0];
    }
    private static final class Missing { int frame; boolean used; int nacks; long lastNack; }
    private static final class Times {
        int frame = -1; long first, complete, decoded, commit; boolean reported;
        long n; boolean usual, alone;   // такт Mac; обычный (не опорный, без дозапросов); одиночный (перед ним экран стоял)
    }
    private final Slot[] slots = new Slot[RING];
    private final Missing[] missing = new Missing[RING];
    private final Times[] times = new Times[RING];

    // события распаковщика (его поток) → сюда
    private static final class DecEvent { final int kind; final long pts, t; DecEvent(int k, long p, long t) { kind = k; pts = p; this.t = t; } }
    private final ConcurrentLinkedQueue<DecEvent> decEvents = new ConcurrentLinkedQueue<>();
    final VideoDecoder.Listener decoderListener = new VideoDecoder.Listener() {
        @Override public void decoded(long ptsUs, long ns) { decEvents.add(new DecEvent(1, ptsUs, ns)); wake(); }
        @Override public void rendered(long ptsUs, long ns) { decEvents.add(new DecEvent(2, ptsUs, ns)); wake(); }
        @Override public void error() { decEvents.add(new DecEvent(3, 0, 0)); wake(); }
        @Override public long releaseAt(long ptsUs) { return Receiver.this.releaseAt(ptsUs); }
    };
    private final ArrayList<Integer> pendingShow = new ArrayList<>();   // распакованы, показа ещё нет
    private boolean firstShown;

    // Расписание показа (как у Pi, docs/STREAM.md, «Фаза»): кадр такта Mac n — в обновление экрана планшета n + J от
    // начала сетки V0. Такты — по displayTime кадров (частоты Mac и планшета — 60), без сверки часов. J — чтобы 98 %
    // обычных кадров успевали; растёт сразу, убывает за 2 спокойные секунды. Одиночный кадр (перед ним экран стоял 6+
    // тактов) — сразу, как готов. Без расписания кадр уходил экрану «сейчас»: два готовых к одному обновлению — один
    // выброшен, следующее обновление без кадра (замер 24.11: показано 43–58 из 60, подёргивания при перетаскивании окна).
    static final long MAC_PERIOD = 16_666_667;
    private static final int ISOLATED_GAP = 6;
    /** Сколько до обновления экрана кадр должен быть отдан, чтобы его показали в это обновление (подобрано замером). */
    static volatile boolean NO_SCHEDULE;   // проверка: files/no-schedule — кадры экрану «сейчас», как раньше
    static volatile long lead = 12_000_000;   // замер 24.11: 6 мс — кадры опаздывают и сталкиваются, 12 — все ровно, 20 — ровно, но на ~10 мс позже
    private boolean haveN;
    private long prevN, prevCapture;
    private volatile long V0;
    private volatile int J;
    private volatile boolean haveJ;
    private final java.util.ArrayDeque<long[]> needJ = new java.util.ArrayDeque<>();   // (когда, какое J нужно)
    private int calmSeconds;
    private final java.util.concurrent.atomic.AtomicLongArray schedN = new java.util.concurrent.atomic.AtomicLongArray(RING);
    private final java.util.concurrent.atomic.AtomicIntegerArray schedId = new java.util.concurrent.atomic.AtomicIntegerArray(RING);
    private int stOnTime, stNow;

    /** Когда отдать экрану распакованный кадр (поток распаковщика): 0 — сразу. */
    long releaseAt(long ptsUs) {
        int id = (int) (ptsUs / 1000), k = Integer.remainderUnsigned(id, RING);
        long n = schedN.get(k);
        if (NO_SCHEDULE || !haveJ || V0 == 0 || schedId.get(k) != id || n < 0) return 0;   // n < 0 — одиночный
        long p = Vsync.period;
        long target = Vsync.snap(V0 + (n + J) * p);   // обновление, в которое показать
        return target - p / 2;                        // середина до него: SurfaceFlinger покажет в нём, не раньше
    }

    // касания (поток экрана) → Mac: очередь, отправка — здесь; нажатие, отпускание, щелчки и края прокрутки — ещё
    // дважды тем же номером, через 3 и 10 мс (потерянное «отпустить» оставило бы кнопку зажатой)
    private final ConcurrentLinkedQueue<int[]> touchIn = new ConcurrentLinkedQueue<>();
    private final ArrayList<long[]> touchRepeat = new ArrayList<>();   // legacy gesture repeats
    private final ConcurrentLinkedQueue<Touch.Frame> touchFrameIn = new ConcurrentLinkedQueue<>();
    private static final class TouchRepeat { final long at; final Touch.Frame frame; TouchRepeat(long at, Touch.Frame frame) { this.at = at; this.frame = frame; } }
    private final ArrayList<TouchRepeat> touchFrameRepeat = new ArrayList<>();
    private final boolean[] touchPointerActive = new boolean[256];
    private final int[] touchPointerX = new int[256], touchPointerY = new int[256];
    private int touchSeq;

    /** Касание — из потока экрана (Touch). */
    // ── видео на экран: что с ним — Mac (из любого потока; уходит потоком приёмника, раз в секунду — повтор) ──
    private final ConcurrentLinkedQueue<Object[]> movieOut = new ConcurrentLinkedQueue<>();
    private Object[] movieLast;
    private long movieLastAt;

    void movieState(int sid, int state, long mediaUs, String text) {
        movieOut.add(new Object[]{sid, state, mediaUs, text == null ? "" : text});
        wake();
    }

    private void sendMovieState(Object[] m) {
        if (!haveSession || !secure) return;
        byte[] t = ((String) m[3]).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int n = Math.min(t.length, 200);
        int o = head(out, MOVIE_STATE, session);
        p32(out, o, (Integer) m[0]);
        out[o + 4] = (byte) (int) (Integer) m[1]; out[o + 5] = (byte) n; p16(out, o + 6, 0);
        p64(out, o + 8, (Long) m[2]);
        System.arraycopy(t, 0, out, o + 16, n);
        send(out, o + 16 + n);
    }

    private void movieTick(long t) {
        Object[] m;
        while ((m = movieOut.poll()) != null) {
            sendMovieState(m);
            int st = (Integer) m[1];
            if (st != 4 && st != 5) movieLast = m;   // «не успеваю» и «снова успеваю» не повторять
            movieLastAt = t;
        }
        if (movieLast != null && (Integer) movieLast[1] != 8 && t - movieLastAt > 1000 * MS) { sendMovieState(movieLast); movieLastAt = t; }
    }

    void touch(int kind, int phase, int x, int y, int dx, int dy) {
        touchIn.add(new int[]{kind, phase, x, y, dx, dy});
        wake();
    }

    /** Raw multi-contact frame from the Android screen thread. */
    void touchFrame(Touch.Frame frame) {
        if (frame == null || frame.count <= 0 || frame.count > Touch.MAX_POINTS) return;
        touchFrameIn.add(frame);
        wake();
    }

    private void sendTouch(long seq, int kind, int phase, int x, int y, int dx, int dy) {
        int o = head(out, TOUCH, session);
        p32(out, o, (int) seq);
        out[o + 4] = (byte) kind; out[o + 5] = (byte) phase;
        p16(out, o + 6, x); p16(out, o + 8, y); p16(out, o + 10, dx); p16(out, o + 12, dy); p16(out, o + 14, 0);
        p64(out, o + 16, now());
        send(out, o + 24);
    }

    /** One encrypted low-latency datagram contains the entire active finger set. */
    private void sendFastTouch(Touch.Frame frame) {
        if (!secure || fastTxA == null || fastMac == null || frame.count <= 0 || frame.count > Touch.MAX_POINTS) return;
        byte[] body = new byte[16 + frame.count * 6];
        p32(body, 0, ++touchSeq);
        p64(body, 4, now());
        body[12] = (byte) frame.count;
        body[13] = 0;
        p16(body, 14, 0);
        for (int i = 0; i < frame.count; i++) {
            int o = 16 + i * 6;
            body[o] = (byte) frame.ids[i];
            body[o + 1] = (byte) frame.phases[i];
            p16(body, o + 2, frame.xs[i]);
            p16(body, o + 4, frame.ys[i]);
        }
        sendFastPacket(FAST_TOUCH, body, fastMac);
    }

    private void sendFastPacket(int type, byte[] body, SocketAddress destination) {
        if (!secure || fastTxA == null || destination == null || ch == null) return;
        head(fastOut, type, hsSession);
        long counter = ++fastTxCounter;
        p64(fastOut, 8, counter);
        int sealedLength = fastTxA.seal(counter, fastOut, 16, body, 0, body.length, fastOut, 16);
        try {
            ch.send(ByteBuffer.wrap(fastOut, 0, 16 + sealedLength), destination);
        } catch (Exception e) {
            Log.w(TAG, "быстрые касания: UDP " + e);
        }
    }

    private Touch.Frame edgeOnly(Touch.Frame frame) {
        int count = 0;
        for (int i = 0; i < frame.count; i++) {
            int phase = frame.phases[i];
            if (phase == Touch.BEGAN || phase == Touch.ENDED || phase == Touch.CANCELLED) count++;
        }
        if (count == 0) return null;
        int[] ids = new int[count], phases = new int[count], xs = new int[count], ys = new int[count];
        for (int i = 0, o = 0; i < frame.count; i++) {
            int phase = frame.phases[i];
            if (phase != Touch.BEGAN && phase != Touch.ENDED && phase != Touch.CANCELLED) continue;
            ids[o] = frame.ids[i]; phases[o] = phase; xs[o] = frame.xs[i]; ys[o] = frame.ys[i]; o++;
        }
        return new Touch.Frame(count, ids, phases, xs, ys, true);
    }

    private Touch.Frame stillRelevantEdges(Touch.Frame edgeFrame) {
        int count = 0;
        for (int i = 0; i < edgeFrame.count; i++) {
            int id = edgeFrame.ids[i] & 0xff, phase = edgeFrame.phases[i];
            if (phase == Touch.BEGAN) {
                // Do not replay an old DOWN after the pointer has already moved or lifted.
                if (touchPointerActive[id] && touchPointerX[id] == edgeFrame.xs[i] && touchPointerY[id] == edgeFrame.ys[i]) count++;
            } else if ((phase == Touch.ENDED || phase == Touch.CANCELLED) && !touchPointerActive[id]) {
                // A stale UP must never terminate a new contact which reused this pointer ID.
                count++;
            }
        }
        if (count == 0) return null;
        int[] ids = new int[count], phases = new int[count], xs = new int[count], ys = new int[count];
        for (int i = 0, o = 0; i < edgeFrame.count; i++) {
            int id = edgeFrame.ids[i] & 0xff, phase = edgeFrame.phases[i];
            boolean keep = phase == Touch.BEGAN
                    ? touchPointerActive[id] && touchPointerX[id] == edgeFrame.xs[i] && touchPointerY[id] == edgeFrame.ys[i]
                    : (phase == Touch.ENDED || phase == Touch.CANCELLED) && !touchPointerActive[id];
            if (!keep) continue;
            ids[o] = edgeFrame.ids[i]; phases[o] = phase; xs[o] = edgeFrame.xs[i]; ys[o] = edgeFrame.ys[i]; o++;
        }
        return new Touch.Frame(count, ids, phases, xs, ys, true);
    }

    private void touches(long t) {
        Touch.Frame frame;
        while ((frame = touchFrameIn.poll()) != null) {
            for (int i = 0; i < frame.count; i++) {
                int id = frame.ids[i] & 0xff, phase = frame.phases[i];
                touchPointerX[id] = frame.xs[i];
                touchPointerY[id] = frame.ys[i];
                touchPointerActive[id] = phase != Touch.ENDED && phase != Touch.CANCELLED;
            }
            if (!haveSession || !secure || fastMac == null) continue;
            sendFastTouch(frame);
            if (frame.hasEdge) {
                Touch.Frame edges = edgeOnly(frame);
                if (edges != null) {
                    touchFrameRepeat.add(new TouchRepeat(t + 3 * MS, edges));
                    touchFrameRepeat.add(new TouchRepeat(t + 10 * MS, edges));
                }
            }
        }
        for (int i = 0; i < touchFrameRepeat.size(); ) {
            TouchRepeat r = touchFrameRepeat.get(i);
            if (t >= r.at) {
                if (haveSession && fastMac != null) {
                    Touch.Frame relevant = stillRelevantEdges(r.frame);
                    if (relevant != null) sendFastTouch(relevant);
                }
                touchFrameRepeat.remove(i);
            } else i++;
        }

        int[] k;
        while ((k = touchIn.poll()) != null) {
            if (k[0] != Touch.DRAG && !(k[0] == Touch.SCROLL && k[1] == 2))
                Log.i(TAG, "касание: " + new String[]{"", "", "нажать", "тащить", "отпустить", "щелчок", "правый щелчок", "прокрутка"}[k[0]] +
                        (k[0] == Touch.SCROLL ? " (фаза " + k[1] + ")" : "") + " " + k[2] + "," + k[3] + (haveSession ? "" : " — сеанса нет"));
            if (!haveSession) continue;
            long seq = ++touchSeq;
            sendTouch(seq, k[0], k[1], k[2], k[3], k[4], k[5]);
            boolean important = k[0] != Touch.DRAG && !(k[0] == Touch.SCROLL && k[1] == 2);
            if (important) {
                touchRepeat.add(new long[]{t + 3 * MS, seq, k[0], k[1], k[2], k[3], k[4], k[5]});
                touchRepeat.add(new long[]{t + 10 * MS, seq, k[0], k[1], k[2], k[3], k[4], k[5]});
            }
        }
        for (int i = 0; i < touchRepeat.size(); ) {
            long[] r = touchRepeat.get(i);
            if (t >= r[0]) {
                if (haveSession) sendTouch(r[1], (int) r[2], (int) r[3], (int) r[4], (int) r[5], (int) r[6], (int) r[7]);
                touchRepeat.remove(i);
            } else i++;
        }
    }

    // курсор
    private int cursorSeq;
    private boolean haveCursorSeq;
    private static final class ShapeAsm { int w, h, hotX, hotY, chunks, got; byte[] data; boolean[] have; }
    private final HashMap<Integer, ShapeAsm> shapeAsm = new HashMap<>();
    private final HashMap<Integer, Long> shapeAsked = new HashMap<>();

    // обои Mac (для заставки без трансляции): собираются из кусков, пишутся в files/wall.hevc
    private int wallId, wallSize, wallCnt, wallGot;
    private byte[] wallData;
    private boolean[] wallHave;
    private boolean wallDone;
    private long wallFirst, wallLast, wallAsked;

    // цифры за секунду — в журнал
    private int stPkts, stFrames, stShown, stReplaced, stLost, stWaitKey, stErrors, stNacks, stRetx, stSaved, stBad, stPings, stCursor;
    private long stBytes;
    private final double[] stDecode = new double[256];
    private int stDecodeN;
    private long nextLog;

    Receiver(Ui ui, Screen screen, File dir) {
        super("receiver");
        this.ui = ui; this.screen = screen; this.dir = dir;
        for (int i = 0; i < RING; i++) { slots[i] = new Slot(); missing[i] = new Missing(); times[i] = new Times(); }
        me = Keys.identity(dir);
        mePub = Keys.pub(me);
        paired = new Keys.Paired(dir);
    }

    /** Отпечаток ключа планшета (первые 8 байт, hex) — для объявления в сети. */
    String id() { return Keys.hex(mePub, 8); }

    void finish() { stopping = true; wake(); }

    private void wake() { Selector s = sel; if (s != null) s.wakeup(); }

    // ── провод USB (UsbLink): пакеты — в очередь потоку приёмника, ответы — туда, откуда пришёл последний пакет ──

    void attachUsb(UsbLink l) {
        UsbLink old = usb;
        usb = l;
        usbRx0 = usbTx0 = 0;
        if (old != null && old != l) old.close("провод: заменён новым");
        Log.i(TAG, "провод: аксессуар открыт — жду Mac");
    }

    @Override public void packet(byte[] b, int off, int n, long t) {
        if (n > in.length) return;
        usbIn.add(new UsbPacket(Arrays.copyOfRange(b, off, off + n), t));
        wake();
    }

    @Override public void closed(UsbLink l, String why) {
        if (usb == l) usb = null;
        Log.i(TAG, why);
    }

    static long now() { return System.nanoTime(); }

    // ── числа little-endian ──
    static int u16(byte[] b, int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8; }
    static int u32(byte[] b, int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24; }
    static long u64(byte[] b, int o) { return (u32(b, o) & 0xffffffffL) | (long) u32(b, o + 4) << 32; }
    static void p16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }
    static void p32(byte[] b, int o, int v) { p16(b, o, v); p16(b, o + 2, v >> 16); }
    static void p64(byte[] b, int o, long v) { p32(b, o, (int) v); p32(b, o + 4, (int) (v >> 32)); }

    private int head(byte[] b, int type, int ses) { p32(b, 0, MAGIC); b[4] = (byte) type; b[5] = 0; p16(b, 6, ses); return 8; }

    private void sendClear(byte[] b, int n) {
        if (mac == null) return;
        out(b, n);
    }

    private void out(byte[] b, int n) {
        if (mac == UsbLink.ADDRESS) { UsbLink u = usb; if (u != null) u.write(b, 0, n); return; }
        try { ch.send(ByteBuffer.wrap(b, 0, n), mac); } catch (Exception ignored) { }
    }

    private final byte[] sealed = new byte[2048];
    /** Зашифрованное: заголовок (открыт) | номер | тело | метка; заголовок и номер — в подписи (AAD). */
    private void send(byte[] msg, int n) {
        if (mac == null || !secure || n < 8 || n + SEAL > 2048) return;
        System.arraycopy(msg, 0, sealed, 0, 8);
        long c = ++txCounter;
        p64(sealed, 8, c);
        int m = txA.seal(c, sealed, 16, msg, 8, n - 8, sealed, 16);
        out(sealed, 16 + m);
    }

    @Override public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        try {
            ch = DatagramChannel.open();
            ch.socket().setReceiveBufferSize(8 << 20);
            ch.socket().bind(new InetSocketAddress(PORT));
            ch.configureBlocking(false);
            sel = Selector.open();
            ch.register(sel, SelectionKey.OP_READ);
        } catch (Exception e) {
            Log.w(TAG, "приёмник: порт " + PORT + " не открыть: " + e);
            return;
        }
        Log.i(TAG, "приёмник: жду Mac на UDP " + PORT + ", ключ " + Keys.hex(mePub, 4) + "…, сопряжённых Mac " + paired.list.size());
        try {   // настройка «без трансляции» с прошлого раза
            String[] v = new String(java.nio.file.Files.readAllBytes(new File(dir, "idle").toPath())).trim().split(" ");
            ui.idle(!"0".equals(v[0]), Integer.parseInt(v[1]), Integer.parseInt(v[2]));
        } catch (Exception ignored) { }
        ui.showIdle();
        nextLog = now() + 1000 * MS;
        while (!stopping) {
            try {
                sel.select(1);
                sel.selectedKeys().clear();
                for (int i = 0; i < 512; i++) {
                    inBuf.clear();
                    SocketAddress from = ch.receive(inBuf);
                    if (from == null) break;
                    onPacket(inBuf.position(), from, now());
                    if (!touchFrameIn.isEmpty()) touches(now());
                }
                for (UsbPacket p; (p = usbIn.poll()) != null; ) {
                    long w = now() - p.t;   // прочитан из провода → взят приёмником
                    usbWaitSum += w; usbWaitN++; if (w > usbWaitMax) usbWaitMax = w;
                    System.arraycopy(p.b, 0, in, 0, p.b.length);
                    onPacket(p.b.length, UsbLink.ADDRESS, p.t);
                }
            } catch (Exception e) {
                Log.w(TAG, "приёмник: " + e);
            }
            decoderEvents();
            checkDecoder();
            touches(now());
            nacks();
            pump();
            tick(now());
            if (now() >= nextLog) { logSecond(); nextLog += 1000 * MS; }
        }
        try { sel.close(); ch.close(); } catch (Exception ignored) { }
        Log.i(TAG, "приёмник: остановлен");
    }

    // ── рукопожатие ──

    private void onPacket(int len, SocketAddress from, long t) {
        if (len < 8 || u32(in, 0) != MAGIC) return;
        int type = in[4] & 0xff;
        if (type == HELLO) { onHello(len, from, t); return; }
        if (type == FAST_HELLO) { onFastHello(len, from); return; }
        if (type == BATTERY) { onBattery(from); return; }
        if (type == MODE || (type >= PAIR_START && type <= PAIR_ABORT)) { onPair(type, len, t); return; }
        if (!secure || u16(in, 6) != hsSession || len < 8 + SEAL) return;
        long c = u64(in, 8);
        System.arraycopy(in, 0, plain, 0, 8);
        int n = rxA.open(c, in, 16, in, 16, len - 16, plain, 8);
        if (n < 0) { stBad++; return; }
        if (!from.equals(mac)) {   // путь сменился: ответы — туда же (подделать нельзя — пакет расшифрован ключом сеанса)
            boolean wasUsb = mac == UsbLink.ADDRESS;
            mac = from;
            if (wasUsb != (from == UsbLink.ADDRESS)) Log.i(TAG, "путь до Mac: " + (from == UsbLink.ADDRESS ? "провод USB" : "Wi-Fi " + from));
        }
        handle(8 + n, t);
    }

    /** Заряд — на открытый вопрос Mac, тому, кто спросил (и без сеанса: строка «Планшет» в панели Mac показывает его
     *  всегда). Открыто: только процент и питание — секрета в них нет. */
    private final byte[] batteryOut = new byte[12];
    private void onBattery(SocketAddress from) {
        int b = ui.battery();
        head(batteryOut, BATTERY, 0);
        batteryOut[8] = (byte) (b & 0xff);            // % (0xff — не узнать)
        batteryOut[9] = (byte) ((b >> 8) & 0xff);     // 0 — не узнать, 1 — разряжается, 2 — заряжается, 3 — полон, 4 — на проводе, не заряжается
        batteryOut[10] = (byte) ((b >> 16) & 0xff);   // питание: 1 — сеть, 2 — USB, 4 — беспроводное, 0 — нет
        batteryOut[11] = 0;
        if (from == UsbLink.ADDRESS) { UsbLink u = usb; if (u != null) u.write(batteryOut, 0, 12); return; }
        try { ch.send(ByteBuffer.wrap(batteryOut, 0, 12), from); } catch (Exception ignored) { }
    }

    /** Hello: новый сеанс — разовый ключ планшета; Mac сопряжён — ключи сеанса из ECDH(разовые) и ECDH(постоянные). */
    private void onHello(int len, SocketAddress from, long t) {
        if (len < 8 + 4 + 2 * L + 1 + 32 || u32(in, 8) != VERSION) return;
        int ses = u16(in, 6), flags = in[5] & 0xff;
        // идёт живой сеанс — чужой Hello его не сбивает (свой Mac с новым сеансом — можно)
        if (haveSession && t - lastFromMac < 3000 * MS && ses != hsSession && !Keys.equal(in, 12, hsMacS, L)) return;
        mac = from;
        if (!hsValid || hsSession != ses) {
            fastRxA = fastTxA = null;
            fastMac = null;
            fastTxCounter = 0;
            hsValid = true;
            hsSession = ses;
            System.arraycopy(in, 12, hsMacS, 0, L);
            System.arraycopy(in, 12 + L, hsMacE, 0, L);
            int nl = Math.min(in[12 + 2 * L] & 0xff, 32);
            hsName = new String(in, 13 + 2 * L, nl, java.nio.charset.StandardCharsets.UTF_8);
            hsE = Keys.generate();
            hsOk = paired.has(hsMacS) && (flags & 1) == 0;   // флаг 1 — Mac просит сопрячь заново
            hsInputOnly = (flags & 2) != 0;
            if (hsOk) {
                byte[] d1 = Keys.dh(hsE.getPrivate(), hsMacE, 0), d2 = Keys.dh(me.getPrivate(), hsMacS, 0);
                if (d1 == null || d2 == null) { hsOk = false; secure = false; }
                else {
                    byte[] sesB = {(byte) ses, (byte) (ses >> 8)};
                    byte[] tr = Keys.cat(Keys.utf8("PopkaDisplay p256 session v1"), hsMacS, mePub, hsMacE, Keys.pub(hsE), sesB);
                    byte[] k = Keys.hkdf(Keys.cat(d1, d2), Keys.sha256(tr), "keys", 64);
                    rxA = new Keys.Aead(k, 0, 1);
                    txA = new Keys.Aead(k, 32, 2);
                    txCounter = 0;
                    byte[] touchSalt = Keys.sha256(Keys.cat(Keys.utf8("PopkaDisplay p256 touch channel v1"), sesB));
                    byte[] touchKeys = Keys.hkdf(k, touchSalt, "touch keys", 64);
                    fastRxA = new Keys.Aead(touchKeys, 0, 3);
                    fastTxA = new Keys.Aead(touchKeys, 32, 4);
                    fastTxCounter = 0;
                    fastMac = null;
                    secure = true;
                    newSession(ses, hsInputOnly);
                    Log.i(TAG, String.format("сеанс %04x: «%s», шифрование включено%s", ses, hsName, hsInputOnly ? ", только мышь" : ""));
                }
            } else {
                secure = false;
                Log.i(TAG, "Mac «" + hsName + "» (" + Keys.hex(hsMacS, 4) + "…) не сопряжён — жду сопряжения");
            }
        }
        if (hsOk) lastFromMac = t;
        sendMode();
    }

    /** Authenticated fast-channel handshake; sender address includes the iPhone's separate UDP source port. */
    private void onFastHello(int len, SocketAddress from) {
        if (!secure || fastRxA == null || u16(in, 6) != hsSession || len < 36) return;
        long counter = u64(in, 8);
        System.arraycopy(in, 0, fastPlain, 0, 8);
        int n = fastRxA.open(counter, in, 16, in, 16, len - 16, fastPlain, 8);
        if (n < 4 || u32(fastPlain, 8) != 1) return;
        boolean changed = !from.equals(fastMac);
        fastMac = from;
        byte[] body = new byte[4];
        p32(body, 0, 1);
        sendFastPacket(FAST_ACK, body, from);
        if (changed) Log.i(TAG, "быстрый канал касаний установлен: " + from);
    }

    private void sendMode() {
        int o = head(out, MODE, hsSession);
        p16(out, o, screen.width); p16(out, o + 2, screen.height); p32(out, o + 4, (int) screen.refreshUhz);
        p16(out, o + 8, screen.mmW); p16(out, o + 10, screen.mmH);
        Arrays.fill(out, o + 12, o + 26, (byte) 0);
        byte[] nm = Keys.utf8(screen.name);
        int nl = Math.min(nm.length, 14);
        while (nl > 0 && nl < nm.length && (nm[nl] & 0xC0) == 0x80) nl--;   // UTF-8 не резать посреди буквы
        System.arraycopy(nm, 0, out, o + 12, nl);
        out[o + 26] = (byte) (hsOk ? 0 : 1);
        System.arraycopy(mePub, 0, out, o + 27, L);
        System.arraycopy(Keys.pub(hsE), 0, out, o + 27 + L, L);
        sendClear(out, o + 27 + 2 * L);
    }

    /** Сопряжение — только для несопряжённого Mac текущего Hello. */
    private void onPair(int type, int len, long t) {
        if (!hsValid || hsOk || u16(in, 6) != hsSession) return;
        switch (type) {
            case PAIR_START: {
                if (!pairOn || pairSession != hsSession) {
                    pairOn = true; pairRevealed = false; pairFails = 0; pairShownSec = -1;
                    pairSession = hsSession;
                    System.arraycopy(hsMacS, 0, pairMacS, 0, L);
                    pairName = hsName;
                    pairE = Keys.generate();
                    pairCommit = Keys.sha256(Keys.utf8("PopkaDisplay p256 commit v1"), Keys.pub(pairE));
                    pairStarted = t;
                    Log.i(TAG, "сопряжение: «" + pairName + "» просит");
                }
                int o = head(out, PAIR_COMMIT, hsSession);
                System.arraycopy(pairCommit, 0, out, o, 32);
                sendClear(out, o + 32);
                break;
            }
            case PAIR_KEY: {
                if (!pairOn || len < 8 + L) return;
                if (!pairRevealed) {
                    System.arraycopy(in, 8, pairMacE, 0, L);
                    byte[] d1 = Keys.dh(pairE.getPrivate(), pairMacE, 0), d2 = Keys.dh(me.getPrivate(), pairMacS, 0);
                    if (d1 == null || d2 == null) return;
                    byte[] tr = Keys.cat(Keys.utf8("PopkaDisplay p256 pair v1"), pairMacS, mePub, pairMacE, Keys.pub(pairE));
                    byte[] k = Keys.hkdf(Keys.cat(d1, d2), Keys.sha256(tr), "pair", 36);
                    long v = ((k[0] & 0xffL) << 24) | ((k[1] & 0xff) << 16) | ((k[2] & 0xff) << 8) | (k[3] & 0xff);
                    pairCode = String.format("%06d", v % 1_000_000);
                    pairConfirm = Arrays.copyOfRange(k, 4, 36);
                    pairRevealed = true;
                    showPairing(t);
                }
                int o = head(out, PAIR_REVEAL, hsSession);
                System.arraycopy(Keys.pub(pairE), 0, out, o, L);
                sendClear(out, o + L);
                break;
            }
            case PAIR_CONFIRM: {
                if (!pairOn || !pairRevealed || len < 40) return;
                byte[] want = Keys.hmac(pairConfirm, Keys.utf8("mac ok"));
                int o = head(out, PAIR_DONE, hsSession);
                Arrays.fill(out, o, o + 33, (byte) 0);
                if (Keys.equal(in, 8, want, 32)) {
                    paired.add(pairMacS, pairName);
                    out[o] = 1;
                    System.arraycopy(Keys.hmac(pairConfirm, Keys.utf8("pi ok")), 0, out, o + 1, 32);
                    sendClear(out, o + 33);
                    Log.i(TAG, "сопряжение: «" + pairName + "» сопряжён");
                    pairOn = false;
                    pairedAt = t;
                    ui.showPaired(pairName);
                } else {
                    sendClear(out, o + 33);
                    if (++pairFails >= 3) endPairing("код не совпал трижды — отменено");
                }
                break;
            }
            case PAIR_ABORT:
                endPairing("Mac отменил");
                break;
        }
    }

    private void showPairing(long t) {
        int left = (int) ((PAIR_TTL - Math.min(PAIR_TTL, t - pairStarted)) / 1000 / MS);
        if (left == pairShownSec) return;
        pairShownSec = left;
        ui.showPairing(pairName, pairCode, left);
    }

    private void endPairing(String why) {
        if (!pairOn) return;
        pairOn = false;
        Log.i(TAG, "сопряжение: " + why);
        if (!haveSession) ui.showIdle();
    }

    private void newSession(int ses, boolean inputOnly) {
        pairOn = false;
        session = ses;
        haveSession = true;
        fastMac = null;
        touchFrameIn.clear();
        touchFrameRepeat.clear();
        Arrays.fill(touchPointerActive, false);
        synced = false; needRecover = true; needKey = true; haveNewest = false;
        for (Slot s : slots) { s.used = false; s.done = false; s.cnt = s.got = 0; }
        for (Missing m : missing) m.used = false;
        for (Times x : times) x.frame = -1;
        pendingShow.clear();
        haveCursorSeq = false;
        sessionStart = now();
        haveN = false; haveJ = false; J = 0; V0 = 0; needJ.clear(); calmSeconds = 0;
        firstShown = false;
        bannerOn = false;
        ui.banner(false);   // прошлый сеанс замолчал с плашкой (программу на Mac перезапустили) — новый её убирает
        try { if (dump != null) dump.close(); } catch (Exception ignored) { }
        dump = null;
        if (new File(dir, "dump-on").exists()) try { dump = new FileOutputStream(new File(dir, "dump.hevc")); } catch (Exception ignored) { }
        if (!inputOnly) ui.showVideo();
        ui.cursor(0, 0, false, 0);
        brightnessDue = true;   // нынешнюю яркость — с первым пингом: тогда у Mac уже есть ключи (раньше — выбросит)
        Log.i(TAG, String.format("сеанс %04x: Mac на связи%s", ses, inputOnly ? " (только мышь — экран не трогаю)" : ""));
    }

    /** Серийный номер планшета — по нему Mac переключает в аксессуар (провод USB) только этот планшет. */
    private void sendDevice(int ses, String serial) {
        byte[] s = Keys.utf8(serial);
        if (s.length == 0 || s.length > 64) return;
        int o = head(out, DEVICE, ses);
        out[o] = (byte) s.length;
        System.arraycopy(s, 0, out, o + 1, s.length);
        send(out, o + 1 + s.length);
    }

    private void sendBrightness(int ses, int percent) {
        int o = head(out, BRIGHTNESS, ses);
        out[o] = (byte) percent; out[o + 1] = 1; out[o + 2] = 0; out[o + 3] = 0;
        send(out, o + 4);
    }

    private void endSession(String why) {
        movieLast = null;
        if (!haveSession) return;
        haveSession = false;
        bannerOn = false;
        Log.i(TAG, String.format("сеанс %04x: %s", session, why));
        ui.cursor(0, 0, false, 0);
        ui.banner(false);
        ui.showIdle();
    }

    // ── сообщения сеанса ──

    private void handle(int len, long t) {
        int type = plain[4] & 0xff, ses = u16(plain, 6);
        switch (type) {
            case PING: {
                if (len < 16) return;
                int o = head(out, PONG, ses);
                p64(out, o, u64(plain, 8));
                p64(out, o + 8, t);
                p64(out, o + 16, now());
                send(out, o + 24);
                stPings++;
                if (haveSession && ses == session) {
                    lastFromMac = t;
                    if (brightnessDue) {   // Mac покажет ползунок; по серийному номеру узнает планшет на USB
                        brightnessDue = false;
                        sendBrightness(session, ui.brightness(-1));
                        sendDevice(session, ui.serial());
                    }
                }
                break;
            }
            case BYE:
                if (haveSession && ses == session) {
                    secure = false;
                    hsValid = false;
                    endSession("Mac ушёл" + ((plain[5] & 1) != 0 ? " (уснул)" : ""));
                }
                break;
            case VIDEO: onVideo(len, t); break;
            case CURSOR: onCursor(len, t); break;
            case SHAPE: onShape(len); break;
            case WALL: if (haveSession && ses == session) onWall(len, t); break;
            case BRIGHTNESS:   // поставить яркость экрана и ответить нынешней
                if (haveSession && ses == session && len >= 12) sendBrightness(session, ui.brightness(Math.min(100, plain[8] & 0xff)));
                break;
            case VIEW:   // поворот: у планшета — флаг 1 «поворачиваться по датчику» (поворот Pi ему не нужен)
                if (haveSession && ses == session && len >= 16) ui.autoRotate((u16(plain, 10) & 1) != 0);
                break;
            case MOVIE_OPEN: {
                if (!haveSession || ses != session || len < 40) return;
                int n = u16(plain, 32);
                if (len < 40 + n) return;
                ui.movieOpen(u32(plain, 8), new String(plain, 40, n, java.nio.charset.StandardCharsets.UTF_8), u64(plain, 16), u32(plain, 12), u64(plain, 24));
                break;
            }
            case MOVIE_TIME:
                if (haveSession && ses == session && len >= 32) ui.movieTime(u32(plain, 8), u64(plain, 16), u32(plain, 12), u64(plain, 24));
                break;
            case MOVIE_STOP:
                if (!haveSession || ses != session || len < 16) return;
                ui.movieStop(u32(plain, 8));
                sendMovieState(new Object[]{u32(plain, 8), 8, 0L, ""});
                break;
            case IDLE: {   // без трансляции: приглушить до % или выключить, через сколько (-1 — никогда); помнить
                if (!haveSession || ses != session || len < 16) return;
                boolean dim = plain[8] != 0;
                int pct = Math.max(0, Math.min(100, plain[9] & 0xff)), delay = Math.max(-1, u32(plain, 12));
                try (FileOutputStream o = new FileOutputStream(new File(dir, "idle"))) {
                    o.write(Keys.utf8((dim ? 1 : 0) + " " + pct + " " + delay + "\n"));
                } catch (Exception ignored) { }
                ui.idle(dim, pct, delay);
                break;
            }
        }
    }

    private void onVideo(int len, long t) {
        if (!haveSession || u16(plain, 6) != session || len < 28) return;
        lastFromMac = t;
        int frame = u32(plain, 8), idx = u16(plain, 12), cnt = u16(plain, 14), size = u32(plain, 16);
        int flags = plain[5] & 0xff, pl = len - 28;
        if (cnt == 0 || idx >= cnt || size < 0 || size > (16 << 20)) return;
        stPkts++; stBytes += len;
        Slot s = slots[Integer.remainderUnsigned(frame, RING)];
        if (!s.used || s.frame != frame) {
            if (s.used && frame - s.frame < 0) return;   // запоздалый пакет старого кадра
            s.used = true; s.frame = frame; s.cnt = cnt; s.got = 0; s.size = size; s.capture = u64(plain, 20);
            s.key = (flags & F_KEY) != 0; s.refresh = (flags & (F_KEY | F_REFRESH)) != 0;
            s.done = false; s.first = t; s.complete = 0; s.nacks = 0; s.lastNack = 0; s.maxIdx = 0;
            if (s.buf.length < size) s.buf = new byte[size];
            if (s.have.length < cnt) s.have = new boolean[cnt]; else Arrays.fill(s.have, 0, cnt, false);
        }
        int off = idx * PAYLOAD;
        if ((flags & F_RETX) != 0) stRetx++;
        if (s.have[idx] || off + pl > s.size) return;
        System.arraycopy(plain, 28, s.buf, off, pl);
        s.have[idx] = true;
        s.last = t;
        if (idx > s.maxIdx) s.maxIdx = idx;
        if (++s.got == s.cnt) { s.complete = t; if (s.nacks > 0) stSaved++; }
        if (!haveNewest || frame - newest > 0) { newest = frame; haveNewest = true; newestAt = t; }
    }

    private void onCursor(int len, long t) {
        if (!haveSession || u16(plain, 6) != session || len < 40) return;
        int seq = u32(plain, 8);
        stCursor++;
        if (haveCursorSeq && seq - cursorSeq <= 0) return;   // старое (пакеты могли перепутаться)
        cursorSeq = seq;
        haveCursorSeq = true;
        int x = (short) u16(plain, 12), y = (short) u16(plain, 14), shape = u32(plain, 16);
        boolean visible = plain[20] != 0;
        ui.cursor(x, y, visible, shape);
        if (visible && !ui.hasShape(shape) && !shapeAsm.containsKey(shape)) {
            Long asked = shapeAsked.get(shape);
            if (asked == null || t - asked > 100 * MS) {
                shapeAsked.put(shape, t);
                int o = head(out, SHAPE_NEED, session);
                p32(out, o, shape);
                send(out, o + 4);
            }
        }
    }

    private void onShape(int len) {
        if (!haveSession || u16(plain, 6) != session || len < 24) return;
        int id = u32(plain, 8), w = u16(plain, 12), h = u16(plain, 14), hx = (short) u16(plain, 16), hy = (short) u16(plain, 18);
        int chunk = u16(plain, 20), chunks = u16(plain, 22);
        if (ui.hasShape(id) || chunks == 0 || chunk >= chunks || w == 0 || h == 0 || w > 512 || h > 512) return;
        ShapeAsm a = shapeAsm.get(id);
        if (a == null || a.chunks != chunks || a.w != w || a.h != h) {
            a = new ShapeAsm();
            a.w = w; a.h = h; a.hotX = hx; a.hotY = hy; a.chunks = chunks;
            a.data = new byte[w * h * 4];
            a.have = new boolean[chunks];
            shapeAsm.put(id, a);
        }
        int off = chunk * PAYLOAD, pl = len - 24;
        if (a.have[chunk] || off + pl > a.data.length) return;
        System.arraycopy(plain, 24, a.data, off, pl);
        a.have[chunk] = true;
        if (++a.got == a.chunks) {
            ui.shape(id, a.w, a.h, a.hotX, a.hotY, a.data);
            shapeAsm.remove(id);
            shapeAsked.remove(id);
        }
    }

    // ── обои ──

    private void onWall(int len, long t) {
        if (len < 20) return;
        int id = u32(plain, 8), idx = u16(plain, 12), cnt = u16(plain, 14), size = u32(plain, 16), n = len - 20;
        if (cnt == 0 || idx >= cnt || size <= 0 || size > (12 << 20) || (long) cnt * PAYLOAD < size) return;
        if (id != wallId || wallData == null) {
            wallId = id; wallSize = size; wallCnt = cnt; wallGot = 0; wallDone = false;
            wallData = new byte[size]; wallHave = new boolean[cnt];
            wallFirst = t;
        }
        if (size != wallSize || cnt != wallCnt) return;
        wallLast = t;
        if (wallDone) { wallAck(); return; }   // повтор после «всё есть» — ответ потерялся
        int off = idx * PAYLOAD;
        if (!wallHave[idx] && off + n <= wallSize && (n == PAYLOAD || idx == cnt - 1)) {
            System.arraycopy(plain, 20, wallData, off, n);
            wallHave[idx] = true;
            wallGot++;
        }
        if (wallGot < wallCnt) { if (idx == cnt - 1) wallAck(); return; }
        wallDone = true;
        boolean saved = false;
        File f = new File(dir, "wall.hevc.new");
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(wallData); saved = f.renameTo(new File(dir, "wall.hevc")); } catch (Exception ignored) { }
        Log.i(TAG, String.format("обои: %d КБ за %.0f мс от Mac%s", wallSize / 1024, (t - wallFirst) / 1e6, saved ? ", записаны" : " — записать не вышло"));
        wallAck();
        if (saved) ui.wallpaper();
    }

    private void wallAck() {
        int o = head(out, WALL_ACK, session);
        p32(out, o, wallId);
        int n = 0;
        for (int i = 0; i < wallCnt && n < 256 && !wallDone; i++) if (!wallHave[i]) { p16(out, o + 6 + n * 2, i); n++; }
        p16(out, o + 4, n);
        send(out, o + 6 + n * 2);
        wallAsked = now();
    }

    // ── кадры: дозапрос, порядок, восстановление ──

    private void recoverRequest(int frame) {
        long t = now();
        if (t - lastRecover < 100 * MS) return;
        lastRecover = t;
        int o = head(out, RECOVER, session);
        out[5] = (byte) (needKey ? 1 : 0);   // распаковщик начал заново — от LTR ему нечего, нужен опорный
        p32(out, o, frame);
        send(out, o + 4);
    }

    /**
     * Дозапрос недостающих пакетов. Дыра ниже уже пришедших (на 3 куска и больше) — сразу; хвост кадра — когда пошёл
     * кадр новее или 6 мс тишины. Повтор — через 8 мс, до 3 раз. До первого опорного — только для опорных.
     */
    private void nacks() {
        if (!haveSession || !haveNewest) return;
        long t = now();
        int from = synced ? next : newest - RING / 2;
        for (int f = from; newest - f >= 0 && f - from < RING; f++) {
            Slot s = slots[Integer.remainderUnsigned(f, RING)];
            if (s.used && s.frame == f) {
                if (s.complete != 0 || s.done || s.nacks >= NACK_TRIES || (!synced && !s.key)) continue;
                if (s.nacks > 0 && t - s.lastNack < 8 * MS) continue;
                boolean tail = newest - f > 0 || t - s.last > 6 * MS;
                int limit = tail ? s.cnt : (s.maxIdx > 2 ? s.maxIdx - 2 : 0);
                int o = head(out, NACK, session);
                p32(out, o, f);
                int n = 0;
                for (int i = 0; i < limit && n < 64; ) {
                    if (s.have[i]) { i++; continue; }
                    int j = i;
                    while (j < limit && !s.have[j]) j++;
                    p16(out, o + 8 + n * 4, i); p16(out, o + 10 + n * 4, j - i);
                    n++;
                    i = j;
                }
                if (n == 0) continue;
                p16(out, o + 4, n); p16(out, o + 6, 0);
                send(out, o + 8 + n * 4);
                s.nacks++; s.lastNack = t; stNacks++;
            } else if (synced && f != newest && f - next >= 0) {   // от кадра ни пакета, а новее уже идёт — весь
                Missing m = missing[Integer.remainderUnsigned(f, RING)];
                if (!m.used || m.frame != f) { m.used = true; m.frame = f; m.nacks = 0; m.lastNack = 0; }
                if (m.nacks >= NACK_TRIES || (m.nacks > 0 && t - m.lastNack < 8 * MS)) continue;
                int o = head(out, NACK, session);
                p32(out, o, f); p16(out, o + 4, 1); p16(out, o + 6, 0); p16(out, o + 8, 0); p16(out, o + 10, 0);
                send(out, o + 12);
                m.nacks++; m.lastNack = t; stNacks++;
            }
        }
    }

    /** Кадры — в распаковщик строго по порядку; не собрался и после дозапросов — «потерян», дальше — с восстановления. */
    private void pump() {
        if (!haveSession) return;
        for (;;) {
            if (!synced) {
                int best = -1;
                boolean keyComing = false;   // опорный уже собирается — не просить второй
                for (int i = 0; i < RING; i++) {
                    Slot s = slots[i];
                    if (!s.used) continue;
                    if (s.complete != 0 && !s.done && s.key && (best < 0 || s.frame - slots[best].frame > 0)) best = i;
                    if (s.key && s.complete == 0 && s.cnt > 0 && (s.nacks < NACK_TRIES || now() - s.lastNack < 10 * MS)) keyComing = true;
                }
                if (best < 0) { if (haveNewest && !keyComing) recoverRequest(newest); return; }
                next = slots[best].frame;
                synced = true;
            }
            Slot s = slots[Integer.remainderUnsigned(next, RING)];
            boolean mine = s.used && s.frame == next;
            if (mine && s.complete != 0 && !s.done) { process(s); next++; continue; }
            if (!haveNewest || newest - next <= 0) {
                // новее ничего нет: кадр собирается или застрял — 100 мс без единого его пакета
                if (mine && s.complete == 0 && now() - s.last > 100 * MS) skip(false);
                else return;
                continue;
            }
            long t = now();
            Missing m = missing[Integer.remainderUnsigned(next, RING)];
            boolean hopeless = mine ? (s.nacks >= NACK_TRIES && t - s.lastNack > 10 * MS)
                                    : (m.used && m.frame == next && m.nacks >= NACK_TRIES && t - m.lastNack > 10 * MS);
            long since = mine ? s.last : newestAt;
            boolean far = newest - next >= RING / 2;
            if (far || hopeless || t - since > 60 * MS) { skip(far); continue; }
            return;
        }
    }

    private void skip(boolean far) {
        stLost++;
        Times x = times[Integer.remainderUnsigned(next, RING)];
        Slot s = slots[Integer.remainderUnsigned(next, RING)];
        x.frame = next; x.first = s.used && s.frame == next ? s.first : 0; x.complete = x.decoded = x.commit = 0; x.reported = true;
        report(next, LOST, 0);
        needRecover = true;
        recoverRequest(next);
        next = far ? newest - RING / 4 : next + 1;
    }

    private void process(Slot s) {
        s.done = true;
        Times x = times[Integer.remainderUnsigned(s.frame, RING)];
        x.frame = s.frame; x.first = s.first; x.complete = s.complete; x.decoded = 0; x.commit = 0; x.reported = false;
        // такт Mac этого кадра: от прошлого — по разнице displayTime (шаг Mac — 60 Гц)
        long n = 0;
        boolean alone = true;
        if (s.capture != 0) {
            n = haveN ? prevN + Math.round((double) (s.capture - prevCapture) / MAC_PERIOD) : 0;
            alone = !haveN || n - prevN >= ISOLATED_GAP;
            prevN = n; prevCapture = s.capture; haveN = true;
            if (V0 == 0) V0 = Vsync.snap(now());
        }
        x.n = n; x.alone = alone; x.usual = !s.refresh && s.nacks == 0;
        int k = Integer.remainderUnsigned(s.frame, RING);
        schedN.set(k, alone ? -1 : n);
        schedId.set(k, s.frame);
        VideoDecoder d = ui.decoder();
        boolean fits = needKey ? s.key : s.refresh;
        if (d == null || (needRecover && !fits)) {
            stWaitKey++;
            x.reported = true;
            report(s.frame, WAIT_RECOVER, 0);
            needRecover = true;
            recoverRequest(s.frame);
            return;
        }
        needRecover = false;
        needKey = false;
        stFrames++;
        byte[] data = s.buf;
        s.buf = new byte[0];   // ячейка возьмёт новый буфер под следующий кадр
        d.submit(data, s.size, (s.frame & 0xffffffffL) * 1000, s.key);
        if (dump != null) {   // проверка: принятый поток — в файл (files/dump-on → files/dump.hevc, до 64 МБ)
            try { dump.write(data, 0, s.size); if (dump.getChannel().position() > (64 << 20)) { dump.close(); dump = null; } }
            catch (Exception e) { dump = null; }
        }
    }
    private FileOutputStream dump;

    /** Распаковщик пересоздан (новая поверхность) или сломан — дальше только с опорного кадра. */
    private void checkDecoder() {
        VideoDecoder d = ui.decoder();
        if (d == decoderSeen) return;
        decoderSeen = d;
        needRecover = true;
        needKey = true;
        pendingShow.clear();
        if (haveSession) recoverRequest(next);
    }

    private void decoderEvents() {
        DecEvent e;
        while ((e = decEvents.poll()) != null) {
            if (e.kind == 3) {
                stErrors++;
                report(next - 1, DECODE_ERROR, 0);
                ui.decoderBroken();   // поток экрана пересоздаст распаковщик — checkDecoder попросит опорный
                continue;
            }
            int id = (int) (e.pts / 1000);
            Times x = times[Integer.remainderUnsigned(id, RING)];
            if (x.frame != id) continue;
            if (e.kind == 1) {
                x.decoded = e.t; x.commit = e.t;
                if (x.alone) stNow++;
                else {
                    stOnTime++;
                    // самое раннее обновление, к которому кадр успевает, — его номер минус номер такта Mac
                    long V = V0, p = Vsync.period;
                    if (V != 0 && x.usual) needJ.add(new long[]{e.t, (long) Math.ceil((double) (e.t + lead - V) / p) - x.n});
                }
                if (stDecodeN < stDecode.length && x.complete != 0) stDecode[stDecodeN++] = (e.t - x.complete) / 1e6;
                pendingShow.add(id);
            } else if (!x.reported) {
                x.reported = true;
                stShown++;
                if (!firstShown) { firstShown = true; ui.firstFrame(); }
                report(id, SHOWN, e.t);
                // кадры до него, распакованные, но не показанные, — заменены свежим
                for (int i = pendingShow.size() - 1; i >= 0; i--) {
                    int p = pendingShow.get(i);
                    if (p - id > 0) continue;
                    pendingShow.remove(i);
                    Times y = times[Integer.remainderUnsigned(p, RING)];
                    if (p != id && y.frame == p && !y.reported) { y.reported = true; stReplaced++; report(p, REPLACED, 0); }
                }
            }
        }
    }

    private void report(int frame, int status, long shown) {
        int o = head(out, REPORT, session);
        p32(out, o, frame);
        out[o + 4] = (byte) status; out[o + 5] = 0; out[o + 6] = 0; out[o + 7] = 0;
        Times x = times[Integer.remainderUnsigned(frame, RING)];
        boolean have = x.frame == frame;
        p64(out, o + 8, have ? x.first : 0);
        p64(out, o + 16, have ? x.complete : 0);
        p64(out, o + 24, have ? x.decoded : 0);
        p64(out, o + 32, have ? x.commit : 0);
        p64(out, o + 40, shown);
        send(out, o + 48);
    }

    // ── раз в цикл ──

    private volatile boolean modeDue;
    /** Экран повернули (альбом ↔ портрет): новые размеры — Mac (Mode тем же сеансом: Mac переведёт дисплей в новое положение). */
    void screenChanged() { modeDue = true; wake(); }

    private void tick(long t) {
        movieTick(t);
        if (modeDue && haveSession && secure) { modeDue = false; sendMode(); Log.i(TAG, "экран повёрнут: " + screen.width + "×" + screen.height + " — Mac"); }
        // распакован, а показа нет 1 с (метки показа MediaCodec приходят пачками и с опозданием) и новее не было (экран стоит) — считать заменённым: Mac подтвердит его LTR
        for (int i = pendingShow.size() - 1; i >= 0; i--) {
            int p = pendingShow.get(i);
            Times y = times[Integer.remainderUnsigned(p, RING)];
            if (y.frame != p || y.reported) { pendingShow.remove(i); continue; }
            if (t - y.decoded > 1000 * MS) { pendingShow.remove(i); y.reported = true; stReplaced++; report(p, REPLACED, 0); }
        }
        if (pairOn && pairRevealed) {
            if (t - pairStarted > PAIR_TTL) endPairing("время вышло");
            else showPairing(t);
        }
        if (pairedAt != 0 && t - pairedAt > 4000 * MS) { pairedAt = 0; if (!haveSession) ui.showIdle(); }
        // обои не собрались: куски перестали идти 0,15 с — сказать Mac, каких нет
        if (!wallDone && wallCnt > 0 && haveSession && t - wallLast > 150 * MS && t - wallAsked > 150 * MS && t - wallFirst < 10000 * MS) wallAck();
        // Mac молчит дольше секунды (Wi-Fi пропал) — плашка на застывшем кадре; пакеты пошли — убрать
        boolean silent = haveSession && lastFromMac != 0 && t - lastFromMac > 1000 * MS;
        if (silent != bannerOn) {
            bannerOn = silent;
            ui.banner(silent);
            Log.i(TAG, String.format("сеанс %04x: %s", session, silent ? "Mac молчит 1 с — плашка «нет связи»" : "связь вернулась"));
        }
        if (haveSession && lastFromMac != 0 && t - lastFromMac > 5000 * MS) endSession("Mac пропал (5 с тишины)");
    }

    /**
     * Раз в секунду: какое J нужно, чтобы 98 % обычных кадров успевали к своему обновлению. Окно — 3 с, а если кадров меньше
     * 20 — последние 60 за минуту; первые 1,5 с сеанса не в счёт; J — не больше 3 сверх наименьшего; растёт сразу,
     * убывает на 1 за 2 спокойные секунды (как tuneJ у Pi).
     */
    private void tuneJ(long t) {
        while (needJ.size() > 60 && t - needJ.peekFirst()[0] > 3000 * MS) needJ.pollFirst();
        while (!needJ.isEmpty() && t - needJ.peekFirst()[0] > 60_000 * MS) needJ.pollFirst();
        ArrayList<Long> v = new ArrayList<>(), recent = new ArrayList<>();
        for (long[] x : needJ) {
            if (x[0] - sessionStart <= 1500 * MS) continue;
            v.add(x[1]);
            if (t - x[0] <= 3000 * MS) recent.add(x[1]);
        }
        if (recent.size() >= 20) v = recent;
        if (v.size() < 10) return;
        java.util.Collections.sort(v);
        int need = (int) Math.min(v.get(v.size() * 98 / 100), v.get(0) + 3);
        if (!haveJ || need > J) { J = need; haveJ = true; calmSeconds = 0; }
        else if (need < J) { if (++calmSeconds >= 2) { J = J - 1; calmSeconds = 0; } }
        else calmSeconds = 0;
    }

    private void logSecond() {
        tuneJ(now());
        UsbLink u = usb;
        if (u != null && u.rxBytes + u.txBytes != usbRx0 + usbTx0) {
            long rx = u.rxBytes, tx = u.txBytes;
            Log.i(TAG, String.format("провод: от Mac %.1f Мбит/с, к Mac %.2f Мбит/с, выброшено %d; очередь к приёмнику %.2f / макс %.1f мс%s",
                    (rx - usbRx0) * 8 / 1e6, (tx - usbTx0) * 8 / 1e6, u.txDropped, usbWaitN == 0 ? 0 : usbWaitSum / 1e6 / usbWaitN,
                    usbWaitMax / 1e6, mac == UsbLink.ADDRESS ? "" : " (сеанс идёт по Wi-Fi)"));
            usbRx0 = rx; usbTx0 = tx; usbWaitSum = usbWaitMax = 0; usbWaitN = 0;
        }
        if (stPkts == 0 && stShown == 0 && stPings == 0 && stCursor == 0) return;
        double[] d = Arrays.copyOf(stDecode, stDecodeN);
        Arrays.sort(d);
        Log.i(TAG, String.format("кадров %d (%.1f Мбит/с), показано %d, заменено %d; дозапросов %d, дослано %d, спасено %d; " +
                        "потеряно %d, ждали восстановления %d, ошибок %d, не прошли проверку %d; собран → распакован %s; курсор %d, пингов %d; " +
                        "по расписанию %d, сразу %d, J %s",
                stFrames, stBytes * 8 / 1e6, stShown, stReplaced, stNacks, stRetx, stSaved, stLost, stWaitKey, stErrors, stBad,
                d.length == 0 ? "—" : String.format("%.1f / макс %.1f мс", d[d.length / 2], d[d.length - 1]), stCursor, stPings,
                stOnTime, stNow, haveJ ? String.valueOf(J) : "—"));
        stPkts = stFrames = stShown = stReplaced = stLost = stWaitKey = stErrors = stNacks = stRetx = stSaved = stBad = stPings = stCursor = 0;
        stOnTime = stNow = 0;
        stBytes = 0; stDecodeN = 0;
    }
}
