package com.popka.display;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/**
 * Экран PopkaDisplay: во весь экран, боком, не гаснет. Картинка Mac — слоем SurfaceView прямо из распаковщика, курсор —
 * своим слоем сверху (CursorView). Без трансляции — заставка дока (SplashView: обои Mac и часы), через сколько выбрано на
 * Mac — приглушить или погасить; новый сеанс будит экран сам. Код сопряжения и «сопряжено» — своим экраном.
 * Док — киоск, когда приложение владелец устройства (Kiosk).
 * Приёмник (Receiver) живёт вместе с экраном; планшет объявляет себя в сети (_popkatablet._udp).
 * Проверка без Mac — `tools/tablet play файл` (TestPlayer): тогда приёмнику распаковщика не даём.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Receiver.Ui {
    private SurfaceView video;
    private CursorView cursor;
    private LinearLayout panel;
    private TextView line1, line2, line3, line4;
    private LinearLayout banner;
    private volatile VideoDecoder decoder;
    private TestPlayer player;
    private Receiver receiver;
    private Receiver.Screen screen;
    private WifiManager.WifiLock wifiLock;
    private NsdManager.RegistrationListener nsd;
    private boolean testMode;
    private final Vsync vsync = new Vsync();
    private Touch touch;
    private volatile boolean videoOn, touchHidesCursor;
    private volatile int touchX = -1000, touchY = -1000;   // последнее касание, пиксели кадра
    private SplashView splash;
    private Kiosk kiosk;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean idleDim; private volatile int idlePercent = 10, idleDelay = 600;   // «без трансляции» с Mac
    private boolean dimmed;
    private volatile int userPercent = -1;   // яркость, выбранная на Mac (files/brightness); -1 — не выбрана: как у планшета
    private final Runnable saveBrightness = this::saveBrightness;
    private final Runnable idleAction = this::idleNow, splashOut = this::revealPicture;
    // Переходы (docs/VIDEO.md, «Переходы»): заставка и картинка перетекают друг в друга за 0,7 с, яркость приглушённого
    // экрана идёт вверх или вниз в то же время (как у монитора Малинки).
    private static final int FADE_MS = 700;
    private android.animation.ValueAnimator brightAnim;
    // Видео на экран (docs/VIDEO.md): планшет сам играет файл на свою поверхность по линии времени Mac.
    private MoviePlayer movie;
    private volatile boolean movieOn;
    // Видео пришло, а поверхности нет (планшет спал — окно ушло с экрана): экран будим, окно — вперёд, видео ждёт
    // поверхность (surfaceCreated) до SURFACE_WAIT_MS; не дождались — ошибка, как раньше сразу.
    private static final int SURFACE_WAIT_MS = 5000;
    private int pendingSid; private String pendingUrl; private long pendingMediaUs, pendingAt; private int pendingRate;
    private boolean pending;
    private final Runnable pendingTimeout = () -> {
        if (!pending) return;
        pending = false;
        Log.w(VideoDecoder.TAG, String.format("видео %08x: поверхность не появилась за %d мс", pendingSid, SURFACE_WAIT_MS));
        receiver.movieState(pendingSid, MoviePlayer.ERROR, 0, getString(R.string.movie_no_surface));
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        testMode = getIntent().getStringExtra("play") != null;
        VideoDecoder.QTI = !new File(getFilesDir(), "no-qti").exists();
        Receiver.NO_SCHEDULE = new File(getFilesDir(), "no-schedule").exists();
        try {   // проверка: запас до обновления экрана (Receiver.lead), мс — files/lead-ms
            Receiver.lead = Long.parseLong(new String(java.nio.file.Files.readAllBytes(new File(getFilesDir(), "lead-ms").toPath())).trim()) * 1_000_000L;
        } catch (Exception ignored) { }
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new SurfaceView(this);
        video.getHolder().addCallback(this);
        root.addView(video, full());
        cursor = new CursorView(this);
        root.addView(cursor, full());
        splash = new SplashView(this);
        splash.setWall(WallImage.load(getFilesDir()));
        root.addView(splash, full());
        panel = buildPanel();
        root.addView(panel, full());
        banner = buildBanner();
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bp.leftMargin = dp(28); bp.topMargin = dp(24);
        root.addView(banner, bp);
        setContentView(root);
        try { userPercent = Integer.parseInt(new String(java.nio.file.Files.readAllBytes(new File(getFilesDir(), "brightness").toPath())).trim()); }
        catch (Exception ignored) { }
        if (userPercent >= 0) setBrightness(level(userPercent));
        touch = new Touch(frame -> {
            if (frame.count > 0) {
                int last = frame.count - 1;
                touchHidesCursor = true; touchX = frame.xs[last]; touchY = frame.ys[last];
                cursor.set(touchX, touchY, false, 0);
            }
            if (receiver != null) receiver.touchFrame(frame);
        }, android.view.ViewConfiguration.get(this).getScaledTouchSlop());
        root.setOnTouchListener((v, e) -> {
            if (!videoOn) { if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) wakeUp(); return true; }   // заставка: касание — ярче и отсчёт заново
            return !testMode && touch.onTouch(e);
        });
        new TestFinger(touch).register(this);   // палец для проверок — только от adb (tools/tablet finger)
        vsync.onFrame = () -> touch.tick();

        applyOrientation();
        screen = measureScreen();
        Log.i(VideoDecoder.TAG, String.format("экран: %d×%d, %.6f Гц, %d×%d мм, «%s»", screen.width, screen.height,
                screen.refreshUhz / 1e6, screen.mmW, screen.mmH, screen.name));
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {   // Wi-Fi без засыпаний между пакетами, пока приложение на экране (Android 10+)
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "popka-display");
            wifiLock.setReferenceCounted(false);
        }
        kiosk = new Kiosk(this);
        if (!testMode) {
            receiver = new Receiver(this, screen, getFilesDir());
            receiver.start();
            announce();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        hideBars();
        if (kiosk != null) kiosk.apply();
        openAccessory();
        if (wifiLock != null) wifiLock.acquire();
        vsync.start(getWindowManager().getDefaultDisplay().getRefreshRate());
    }

    @Override protected void onPause() {
        super.onPause();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        vsync.stop();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (receiver != null) receiver.finish();
        if (kiosk != null) kiosk.unregister();
        try { unregisterReceiver(usbEvents); } catch (Exception ignored) { }
        ui.removeCallbacks(usbPoll);
        if (usbLink != null) usbLink.close("провод: приложение закрыто");
        if (nsd != null) {
            try { ((NsdManager) getSystemService(Context.NSD_SERVICE)).unregisterService(nsd); } catch (Exception ignored) { }
        }
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) hideBars();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (UsbManager.ACTION_USB_ACCESSORY_ATTACHED.equals(intent.getAction())) openAccessory();   // Mac включил провод
    }

    // ── провод USB (UsbLink, docs/TABLET.md «Провод USB»): Mac переключает планшет в аксессуар «Popka PopkaDisplay» ──

    private static final String USB_PERMISSION = "com.popka.display.USB_PERMISSION";
    private UsbLink usbLink;
    private boolean usbAsked, usbRegistered;
    private final BroadcastReceiver usbEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (UsbManager.ACTION_USB_ACCESSORY_DETACHED.equals(i.getAction())) {
                if (usbLink != null) usbLink.close("провод: отключён");
                usbAsked = false;   // разрешение на аксессуар живёт до отключения (без «по умолчанию») — спросить снова
            } else {   // ответили на вопрос о разрешении — закрепить снова и открыть провод
                if (kiosk != null) kiosk.apply();
                openAccessory();
            }
        }
    };

    /** Аксессуар появился, а знака от системы нет (без «по умолчанию» она шлёт его через окно выбора, которое киоск не
     *  пускает) — смотреть самим раз в 2 с, пока провода нет. */
    private final Runnable usbPoll = new Runnable() {
        @Override public void run() {
            if (usbLink == null || !usbLink.alive()) openAccessory();
            ui.postDelayed(this, 2000);
        }
    };

    private void openAccessory() {
        if (receiver == null) return;
        UsbManager um = (UsbManager) getSystemService(Context.USB_SERVICE);
        if (um == null) return;
        if (!usbRegistered) {
            IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED);
            f.addAction(USB_PERMISSION);
            // Android 13+ требует явно указать, доступен ли динамический BroadcastReceiver извне.
            // Этот приёмник обслуживает системное USB-отключение и наш PendingIntent — наружу его не экспортируем.
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbEvents, f, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(usbEvents, f);
            usbRegistered = true;
            ui.postDelayed(usbPoll, 2000);
        }
        UsbAccessory[] list = um.getAccessoryList();
        if (list == null) return;
        for (UsbAccessory a : list) {
            if (!"Popka".equals(a.getManufacturer()) || !"PopkaDisplay".equals(a.getModel())) continue;
            if (usbLink != null && usbLink.alive()) return;
            if (!um.hasPermission(a)) {
                if (!usbAsked) {   // один раз: «использовать по умолчанию» — дальше планшет открывает провод сам
                    usbAsked = true;
                    Log.i(VideoDecoder.TAG, "провод: прошу разрешение на аксессуар");
                    if (kiosk != null) kiosk.unpin();   // окно вопроса — системное: закреплённое приложение его не пускает
                    // UsbManager добавляет USB_ACCESSORY в Intent, поэтому PendingIntent должен быть mutable.
                    int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                    PendingIntent permission = PendingIntent.getBroadcast(
                            this, 0, new Intent(USB_PERMISSION).setPackage(getPackageName()), flags);
                    um.requestPermission(a, permission);
                }
                return;
            }
            ParcelFileDescriptor pfd = um.openAccessory(a);
            if (pfd == null) { Log.w(VideoDecoder.TAG, "провод: аксессуар не открыть"); return; }
            usbLink = new UsbLink(pfd, receiver);
            receiver.attachUsb(usbLink);
            return;
        }
    }

    /** Серийный номер (как его видит Mac на USB) — может только владелец устройства с правом READ_PHONE_STATE. */
    private volatile String serial;
    /** Заряд для Mac (Receiver.BATTERY): последнее объявление системы ACTION_BATTERY_CHANGED (оно «липкое» — без
     *  подписки). Состояние — своё: 1 разряжается, 2 заряжается, 3 полон, 4 на проводе, но не заряжается. */
    @Override public int battery() {
        Intent b;
        try { b = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)); } catch (Exception e) { b = null; }
        if (b == null) return 0xff;
        int level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1), scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
        int pct = level < 0 || scale <= 0 ? 0xff : Math.max(0, Math.min(100, Math.round(level * 100f / scale)));
        int st;
        switch (b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)) {
            case android.os.BatteryManager.BATTERY_STATUS_DISCHARGING: st = 1; break;
            case android.os.BatteryManager.BATTERY_STATUS_CHARGING: st = 2; break;
            case android.os.BatteryManager.BATTERY_STATUS_FULL: st = 3; break;
            case android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING: st = 4; break;
            default: st = 0;
        }
        int plugged = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) & 0xff;
        return pct | st << 8 | plugged << 16;
    }

    @Override public String serial() {
        if (serial == null) {   // не вышло — спросить в следующий раз (право выдаётся при выходе на экран, Kiosk.apply)
            try { serial = Build.getSerial(); } catch (Exception e) { Log.w(VideoDecoder.TAG, "серийный номер: " + e); return ""; }
        }
        return serial;
    }

    /** Во весь экран: без строки состояния и панели навигации; жест от края показывает их ненадолго. */
    private void hideBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    /** Экран планшета, как он сейчас повёрнут (портрет — уже, чем выше): пиксели, точная частота, размер в мм (по dpi
     *  панели), имя устройства. */
    private Receiver.Screen measureScreen() {
        Display d = getWindowManager().getDefaultDisplay();
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        Receiver.Screen s = new Receiver.Screen();
        s.width = m.widthPixels;
        s.height = m.heightPixels;
        s.mmW = Math.round(s.width / m.xdpi * 25.4f);
        s.mmH = Math.round(s.height / m.ydpi * 25.4f);
        s.refreshUhz = Math.round(d.getRefreshRate() * 1e6);
        String name = Settings.Global.getString(getContentResolver(), "device_name");
        s.name = name != null && !name.isEmpty() ? name : Build.MODEL;
        return s;
    }

    /** Объявить себя в сети: Mac найдёт планшет сам (Bonjour, _popkatablet._udp; в TXT — версия, отпечаток ключа, имя). */
    private void announce() {
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(screen.name);
        info.setServiceType("_popkatablet._udp");
        info.setPort(Receiver.PORT);
        info.setAttribute("v", String.valueOf(Receiver.VERSION));
        info.setAttribute("id", receiver.id());
        info.setAttribute("monitor", screen.name);
        nsd = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo s) { Log.i(VideoDecoder.TAG, "объявлен в сети: " + s.getServiceName() + " (_popkatablet._udp), id " + receiver.id()); }
            @Override public void onRegistrationFailed(NsdServiceInfo s, int e) { Log.w(VideoDecoder.TAG, "объявить в сети не вышло: " + e); }
            @Override public void onServiceUnregistered(NsdServiceInfo s) { }
            @Override public void onUnregistrationFailed(NsdServiceInfo s, int e) { }
        };
        try { ((NsdManager) getSystemService(Context.NSD_SERVICE)).registerService(info, NsdManager.PROTOCOL_DNS_SD, nsd); }
        catch (Exception e) { Log.w(VideoDecoder.TAG, "объявить в сети: " + e); nsd = null; }
    }

    // ── поверхность и распаковщик ──

    @Override public void surfaceCreated(SurfaceHolder h) {
        if (testMode) { startTest(h); return; }
        if (pending) {   // видео ждало поверхность — оно и берёт её (распаковщик стола ему не нужен)
            pending = false;
            ui.removeCallbacks(pendingTimeout);
            Log.i(VideoDecoder.TAG, String.format("видео %08x: поверхность появилась — начинаю", pendingSid));
            openMovie(pendingSid, pendingUrl, pendingMediaUs, pendingRate, pendingAt);
            return;
        }
        makeDecoder(h);
    }
    @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int hgt) {
        // повернули альбом ↔ портрет (поворот по датчику): размеры — новые, распаковщик — под них, Mac — переведёт
        // дисплей в новое положение; переворот на 180° — размеры те же, Android поворачивает сам
        if (!testMode && !movieOn && (w > hgt) != (screen.width > screen.height) && screen.width > 0) {
            Receiver.Screen n = measureScreen();
            screen.width = n.width; screen.height = n.height; screen.mmW = n.mmW; screen.mmH = n.mmH;
            Log.i(VideoDecoder.TAG, "экран повернули: " + screen.width + "×" + screen.height);
            VideoDecoder d = decoder;
            decoder = null;
            if (d != null) d.release();
            makeDecoder(h);
            if (receiver != null) receiver.screenChanged();
        }
        float sc = screen.width > 0 ? (float) w / screen.width : 1;   // кадр — во весь экран, в том же положении
        cursor.setScale(sc);
        touch.setScale(sc);
    }

    // ── поворот по датчику (настройка «Поворачивать по датчику» на Mac; помнится в files/autorotate) ──

    private boolean autoRotateOn() { return !new File(getFilesDir(), "autorotate-off").exists(); }

    @Override public void autoRotate(boolean on) {
        File off = new File(getFilesDir(), "autorotate-off");
        try { if (on) off.delete(); else off.createNewFile(); } catch (Exception ignored) { }
        runOnUiThread(this::applyOrientation);
    }

    private void applyOrientation() {
        int want = autoRotateOn() ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                                  : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        if (getRequestedOrientation() != want) {
            setRequestedOrientation(want);
            Log.i(VideoDecoder.TAG, "поворот по датчику: " + (autoRotateOn() ? "да" : "нет — только альбом"));
        }
    }
    @Override public void surfaceDestroyed(SurfaceHolder h) {
        if (player != null) { player.finish(); player = null; }
        VideoDecoder d = decoder;
        decoder = null;
        if (d != null) d.release();
    }

    private void makeDecoder(SurfaceHolder h) {
        try {
            decoder = new VideoDecoder(h.getSurface(), screen.width, screen.height, Math.round(screen.refreshUhz / 1e6f), 72,
                    VideoDecoder.Release.NOW, receiver.decoderListener);
        } catch (Exception e) {
            Log.w(VideoDecoder.TAG, "распаковщик не создан: " + e);
        }
    }

    private void startTest(SurfaceHolder h) {
        File f = new File(getExternalFilesDir(null), getIntent().getStringExtra("play"));
        int fps = getIntent().getIntExtra("fps", 60);
        VideoDecoder.Release rel = "pts".equals(getIntent().getStringExtra("release")) ? VideoDecoder.Release.PTS : VideoDecoder.Release.NOW;
        try {
            decoder = new VideoDecoder(h.getSurface(), 2560, 1600, fps, getIntent().getIntExtra("op", 72), rel, null);
            player = new TestPlayer(f, fps, decoder);
            player.start();
            panel.setVisibility(View.GONE);
        } catch (Exception e) {
            Log.w(VideoDecoder.TAG, "проверка не началась: " + e);
        }
    }

    // ── Receiver.Ui (зовётся из потока приёмника) ──

    @Override public VideoDecoder decoder() { return decoder; }

    @Override public void decoderBroken() {
        runOnUiThread(() -> {
            VideoDecoder d = decoder;
            decoder = null;
            if (d != null) d.release();
            if (video.getHolder().getSurface().isValid()) makeDecoder(video.getHolder());
        });
    }

    /** Mac нет: картинка перетекает в заставку (обои и часы) за 0,7 с; через сколько выбрано — приглушить (сразу —
     *  вместе с перетеканием) или погасить. Шло видео — кончается под заставкой. */
    @Override public void showIdle() {
        videoOn = false;
        runOnUiThread(() -> {
            panel.setVisibility(View.GONE);
            ui.removeCallbacks(splashOut);
            endMovie();
            fadeSplash(true);
            scheduleIdle();
        });
    }

    @Override public void showPairing(String mac, String code, int secondsLeft) {
        runOnUiThread(() -> {
            panel.setVisibility(View.VISIBLE);
            line1.setText("PopkaDisplay · " + screen.name);
            line2.setText(getString(R.string.pair_request, mac));
            line3.setText(code.length() == 6 ? code.substring(0, 3) + " " + code.substring(3) : code);
            line4.setText(getString(R.string.pair_hint, secondsLeft));
        });
    }

    @Override public void showPaired(String mac) {
        runOnUiThread(() -> {
            panel.setVisibility(View.VISIBLE);
            line1.setText("PopkaDisplay · " + screen.name);
            line2.setText(getString(R.string.paired, mac));
            line3.setText("");
            line4.setText(R.string.paired_hint);
        });
    }

    /** Сеанс: погашенный экран включить; заставка ждёт первого кадра и с ним перетекает в картинку, яркость — вверх
     *  в то же время (не пришёл за 1,5 с — всё равно). */
    @Override public void showVideo() {
        videoOn = true;
        runOnUiThread(() -> {
            panel.setVisibility(View.GONE);
            ui.removeCallbacks(idleAction);
            endMovie();
            wakeScreen();
            ui.removeCallbacks(splashOut);
            ui.postDelayed(splashOut, 1500);
        });
    }

    @Override public void firstFrame() { ui.post(() -> { if (videoOn) { ui.removeCallbacks(splashOut); revealPicture(); } }); }

    /** Первый кадр на экране: часы уходят, потом заставка перетекает в картинку и приглушённый экран становится ярче —
     *  за 0,7 с. */
    private void revealPicture() {
        fadeSplash(false, () -> { if (dimmed) { rampBrightness(normalLevel()); dimmed = false; } });
    }

    // ── видео на экран (Receiver.Ui; зовётся из потока приёмника) ──

    @Override public void movieOpen(int sid, String url, long mediaUs, int rate, long at) {
        runOnUiThread(() -> {
            if (movie != null && movie.sid == sid) { movie.timeline(mediaUs, rate, at); return; }
            if (videoOn && !movieOn) { receiver.movieState(sid, MoviePlayer.ERROR, 0, getString(R.string.movie_busy)); return; }
            if (!video.getHolder().getSurface().isValid()) {
                pending = true;
                pendingSid = sid; pendingUrl = url; pendingMediaUs = mediaUs; pendingRate = rate; pendingAt = at;
                ui.removeCallbacks(pendingTimeout);
                ui.postDelayed(pendingTimeout, SURFACE_WAIT_MS);
                Log.i(VideoDecoder.TAG, String.format("видео %08x: поверхности нет (экран спит?) — бужу, жду до %d мс", sid, SURFACE_WAIT_MS));
                wakeScreen();
                toFront();
                return;
            }
            openMovie(sid, url, mediaUs, rate, at);
        });
    }

    /** Видео на поверхность (она есть; зовётся в потоке окна). */
    private void openMovie(int sid, String url, long mediaUs, int rate, long at) {
        {
            if (movie != null) stopMovie(movie, false);
            VideoDecoder d = decoder;   // поверхность — видео: поток стола сейчас не идёт
            decoder = null;
            if (d != null) d.release();
            movieOn = true;
            videoOn = true;
            panel.setVisibility(View.GONE);
            ui.removeCallbacks(idleAction);
            ui.removeCallbacks(splashOut);
            wakeScreen();
            Log.i(VideoDecoder.TAG, String.format("видео %08x: %s (с %.3f с)", sid, url, mediaUs / 1e6));
            movie = new MoviePlayer(sid, url, video.getHolder().getSurface(), mediaUs, rate, at, new MoviePlayer.Listener() {
                @Override public void state(int s, int st, long media, String text) {
                    receiver.movieState(s, st, media, text);
                    if (st == MoviePlayer.SHOWN) ui.post(() -> { if (movie != null && movie.sid == s) revealPicture(); });
                    if (st == MoviePlayer.ERROR) ui.post(() -> { if (movie != null && movie.sid == s) { videoOn = false; endMovie(); fadeSplash(true); scheduleIdle(); } });
                }
                @Override public void size(int s, int w, int h) { ui.post(() -> { if (movie != null && movie.sid == s) fitVideo(w, h); }); }
            });
            movie.start();
        }
    }

    /** Окно — вперёд (планшет спал: после пробуждения на экране может быть не оно). */
    private void toFront() {
        android.content.Intent i = new android.content.Intent(this, MainActivity.class);
        i.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); } catch (Exception e) { Log.w(VideoDecoder.TAG, "окно вперёд: " + e); }
    }

    @Override public void movieTime(int sid, long mediaUs, int rate, long at) {
        ui.post(() -> {
            if (movie != null && movie.sid == sid) movie.timeline(mediaUs, rate, at);
            else if (pending && pendingSid == sid) { pendingMediaUs = mediaUs; pendingRate = rate; pendingAt = at; }
        });
    }

    /** Mac убрал видео: оно перетекает в заставку за 0,7 с (кадры идут, пока перетекает), потом кончается. */
    @Override public void movieStop(int sid) {
        ui.post(() -> {
            if (pending && pendingSid == sid) { pending = false; ui.removeCallbacks(pendingTimeout); return; }
            if (movie == null || movie.sid != sid) return;
            videoOn = false;
            fadeSplash(true);
            scheduleIdle();
            endMovie();
        });
    }

    /** Видео кончить: проигрыватель — стоп (своим потоком, он ждёт распаковщик), поверхность — снова потоку стола. */
    private void endMovie() {
        MoviePlayer m = movie;
        if (m == null) return;
        movie = null;
        stopMovie(m, true);
    }

    private void stopMovie(MoviePlayer m, boolean later) {
        new Thread(() -> {
            if (later) try { Thread.sleep(FADE_MS); } catch (InterruptedException ignored) { }   // пока перетекает — пусть идёт
            m.stop();
            ui.post(() -> {
                if (movie != null) return;   // уже новое видео
                movieOn = false;
                video.setLayoutParams(full());
                if (decoder == null && video.getHolder().getSurface().isValid()) makeDecoder(video.getHolder());
            });
        }, "movie-stop").start();
    }

    /** Картинка видео — вписать в экран (полосы по краям), середина — в середине. */
    private void fitVideo(int w, int h) {
        View root = (View) video.getParent();
        int W = root.getWidth(), H = root.getHeight();
        if (W <= 0 || H <= 0 || w <= 0 || h <= 0) return;
        int fw = W, fh = (int) ((long) W * h / w);
        if (fh > H) { fh = H; fw = (int) ((long) H * w / h); }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(fw, fh, android.view.Gravity.CENTER);
        video.setLayoutParams(lp);
    }

    @Override public void wallpaper() {
        new Thread(() -> {
            try {
                long t0 = System.nanoTime();
                android.graphics.Bitmap b = WallImage.decodeAndSave(getFilesDir());
                Log.i(VideoDecoder.TAG, String.format("обои: %d×%d, распакованы за %.0f мс", b.getWidth(), b.getHeight(), (System.nanoTime() - t0) / 1e6));
                ui.post(() -> splash.setWall(b));
            } catch (Exception e) {
                Log.w(VideoDecoder.TAG, "обои: " + e);
            }
        }, "wallpaper").start();
    }

    @Override public void idle(boolean dim, int percent, int delay) {
        idleDim = dim; idlePercent = percent; idleDelay = delay;
        Log.i(VideoDecoder.TAG, "без трансляции: " + (delay < 0 ? "не трогать" : (dim ? "приглушить до " + percent + " %" : "погасить") + " через " + delay + " с"));
        ui.post(() -> { if (!videoOn) scheduleIdle(); });
    }

    /** Заставка: приходит — обои растворяют картинку за 0,7 с, часы с датой выходят потом, через 0,5 с от начала
     *  (SplashView.revealFace; пользователь 25.11: «промежуток перед часами немножко сократить» — было 0,85 с); уходит —
     *  сначала часы (0,3 с), потом обои растворяются в картинку за 0,7 с, и с ними — яркость (then). */
    private void fadeSplash(boolean in) { fadeSplash(in, null); }

    private void fadeSplash(boolean in, Runnable then) {
        splash.animate().cancel();
        if (in) {
            boolean shown = splash.getVisibility() == View.VISIBLE && splash.getAlpha() > 0.99f;
            splash.setVisibility(View.VISIBLE);
            if (!shown) splash.revealFace(500); else splash.keepFace();   // уже стоит — часы на месте
            splash.animate().alpha(1f).setDuration(FADE_MS).start();
        } else {
            splash.hideFace(() -> {
                if (!videoOn) return;   // пока уходили часы, Mac снова ушёл
                if (then != null) then.run();
                splash.animate().alpha(0f).setDuration(FADE_MS).withEndAction(() -> { if (videoOn) splash.setVisibility(View.GONE); }).start();
            });
        }
    }

    /** Без трансляции: «сразу» и приглушить — вместе с перетеканием в заставку; погасить — когда заставка встала. */
    private void scheduleIdle() {
        ui.removeCallbacks(idleAction);
        if (idleDelay >= 0) ui.postDelayed(idleAction, Math.max(idleDim ? 0 : FADE_MS + 50, idleDelay * 1000L));
    }

    /** Яркость окна — плавно к to за 0,7 с. */
    private void rampBrightness(float to) {
        if (brightAnim != null) brightAnim.cancel();
        float from = getWindow().getAttributes().screenBrightness;
        if (from < 0) from = systemLevel();
        brightAnim = android.animation.ValueAnimator.ofFloat(from, to).setDuration(FADE_MS);
        brightAnim.addUpdateListener(a -> setBrightness((float) a.getAnimatedValue()));
        brightAnim.start();
    }

    /** Обычная яркость: выбранная на Mac, иначе — как у системы. */
    private float normalLevel() { return userPercent >= 0 ? level(userPercent) : systemLevel(); }

    private float systemLevel() {
        try { return Math.max(1, android.provider.Settings.System.getInt(getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS)) / 255f; }
        catch (Exception e) { return 0.5f; }
    }

    /** Без трансляции столько, сколько выбрано: приглушить экран или погасить (погасить может только владелец устройства — иначе до минимума). */
    private void idleNow() {
        if (videoOn) return;
        if (!idleDim && kiosk.screenOff()) { Log.i(VideoDecoder.TAG, "без трансляции: экран погашен"); return; }
        float dim = idleDim ? Math.max(0.01f, idlePercent / 100f) : 0.01f;
        rampBrightness(userPercent >= 0 ? Math.min(dim, level(userPercent)) : dim);   // приглушить — не ярче выбранной, плавно
        dimmed = true;
        Log.i(VideoDecoder.TAG, "без трансляции: экран приглушён до " + (idleDim ? idlePercent : 1) + " %");
    }

    /** Касание заставки: экран погашен — включить; приглушён — плавно вернуть яркость; отсчёт заново. */
    private void wakeUp() {
        wakeScreen();
        if (dimmed) { rampBrightness(normalLevel()); dimmed = false; }
        if (!videoOn) scheduleIdle();
    }

    /** Экран погашен — включить (яркость не трогать: её вернёт первый кадр). */
    private void wakeScreen() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) {
            @SuppressWarnings("deprecation")
            android.os.PowerManager.WakeLock w = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP | android.os.PowerManager.ON_AFTER_RELEASE, "popka:wake");
            w.acquire(3000);
            Log.i(VideoDecoder.TAG, "экран включён");
        }
    }

    /**
     * Яркость с Mac: проценты — доля подсветки (0…255 Android, как DDC/CI монитора у Pi — ровно по подсветке), ставится
     * яркостью окна: приложение на экране всегда, автояркость планшета тогда не вмешивается. Помнится в files/brightness
     * (переживает перезапуск). Не выбрана — ответ: нынешняя яркость системы, сама она не трогается.
     */
    @Override public int brightness(int percent) {
        if (percent < 0) {
            if (userPercent >= 0) return userPercent;
            try {
                int v = android.provider.Settings.System.getInt(getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS);
                return Math.max(0, Math.min(100, Math.round(v * 100f / 255)));
            } catch (Exception e) {
                return 50;
            }
        }
        userPercent = percent;
        ui.post(() -> {
            if (!dimmed) { if (brightAnim != null) brightAnim.cancel(); setBrightness(level(percent)); }
            ui.removeCallbacks(saveBrightness);
            ui.postDelayed(saveBrightness, 1000);   // ползунок тянут — записать, когда остановится
        });
        return percent;
    }

    /** Проценты → яркость окна; 0 — самая тусклая подсветка, но не выключенная. */
    private static float level(int percent) { return Math.max(1, Math.round(percent * 255f / 100)) / 255f; }

    private void saveBrightness() {
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(new File(getFilesDir(), "brightness"))) {
            o.write((userPercent + "\n").getBytes());
            Log.i(VideoDecoder.TAG, "яркость: " + userPercent + " % (с Mac)");
        } catch (Exception e) {
            Log.w(VideoDecoder.TAG, "яркость не записать: " + e);
        }
    }

    private void setBrightness(float v) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = v;
        getWindow().setAttributes(lp);
    }

    @Override public void banner(boolean silent) { runOnUiThread(() -> banner.setVisibility(silent ? View.VISIBLE : View.GONE)); }

    /** Курсор Mac: после касания спрятан, пока его место — место пальца; мышь сдвинула его — снова виден. */
    @Override public void cursor(int x, int y, boolean visible, int shape) {
        if (touchHidesCursor) {
            if (Math.abs(x - touchX) <= 3 && Math.abs(y - touchY) <= 3) visible = false;
            else touchHidesCursor = false;
        }
        cursor.set(x, y, visible, shape);
    }

    @Override public void shape(int id, int w, int h, int hotX, int hotY, byte[] bgra) { cursor.addShape(id, w, h, hotX, hotY, bgra); }

    @Override public boolean hasShape(int id) { return cursor.hasShape(id); }

    // ── свой экран ──

    private LinearLayout buildPanel() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setGravity(Gravity.CENTER);
        p.setBackgroundColor(Color.BLACK);
        line1 = text(18, 0xFFAEAEB2, false);
        line2 = text(30, 0xFFF5F5F7, false);
        line3 = text(120, 0xFFFFFFFF, true);
        line4 = text(18, 0xFFAEAEB2, false);
        p.addView(line1); p.addView(line2); p.addView(line3); p.addView(line4);
        return p;
    }

    private TextView text(float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        t.setPadding(0, dp(8), 0, dp(8));
        return t;
    }

    private LinearLayout buildBanner() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE61C1C1E);
        bg.setCornerRadius(dp(14));
        b.setBackground(bg);
        b.setPadding(dp(20), dp(14), dp(20), dp(14));
        TextView t = new TextView(this);
        t.setText(R.string.lost_title);
        t.setTextColor(0xFFF5F5F7);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        TextView s = new TextView(this);
        s.setText(R.string.lost_hint);
        s.setTextColor(0xFFAEAEB2);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.addView(t); b.addView(s);
        b.setVisibility(View.GONE);
        return b;
    }

    private static String address() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                if (n.getName().startsWith("wlan"))
                    for (InetAddress a : Collections.list(n.getInetAddresses()))
                        if (a instanceof Inet4Address) return a.getHostAddress();
        } catch (Exception ignored) { }
        return "";
    }

    private FrameLayout.LayoutParams full() {
        return new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
