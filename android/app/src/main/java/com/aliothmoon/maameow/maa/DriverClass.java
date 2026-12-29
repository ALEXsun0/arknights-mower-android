package com.aliothmoon.maameow.maa;

import android.os.SystemClock;
import com.aliothmoon.maameow.mower.BackgroundGameService;
import java.util.concurrent.atomic.AtomicLong;

/** Android MAA callbacks target only the app-owned background display. */
public final class DriverClass {
    public static boolean startApp(String pkg, int displayId, boolean forceStop) {
        BackgroundGameService service = BackgroundGameService.getCurrent();
        if (service == null) return false;
        if (forceStop) service.mowerGame(pkg, false);
        return service.mowerGame(pkg, true);
    }

    private static volatile long lastDownMs;
    private static volatile long lastUpMs;
    private static final AtomicLong rejected = new AtomicLong();

    public static String touchDiagnostics() {
        return "uptime_ms=" + SystemClock.uptimeMillis() + " down_ms=" + lastDownMs
                + " up_ms=" + lastUpMs + " rejected=" + rejected.get();
    }

    private static boolean record(boolean accepted) {
        if (!accepted) rejected.incrementAndGet();
        return accepted;
    }

    public static boolean touchDown(int x, int y, int contact, int display) {
        lastDownMs = SystemClock.uptimeMillis();
        return record(InputControlUtils.down(x, y, contact, display));
    }

    public static boolean touchMove(int x, int y, int contact, int display) {
        return record(InputControlUtils.move(x, y, contact, display));
    }

    public static boolean touchUp(int x, int y, int contact, int display) {
        lastUpMs = SystemClock.uptimeMillis();
        return record(InputControlUtils.up(x, y, contact, display));
    }
    public static boolean keyDown(int key,int display) { return InputControlUtils.keyDown(key,display); }
    public static boolean keyUp(int key,int display) { return InputControlUtils.keyUp(key,display); }
}
