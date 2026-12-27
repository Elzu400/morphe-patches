package app.morphe.extension.music.patches.jam;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.Window;
import android.widget.Toast;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.preference.SeekBarPreference;

/** Lets the volume buttons of the phone change the volume of the PC during a session. */
final class SonoraKeys {
    private static final Set<Window> wrapped = Collections.newSetFromMap(new WeakHashMap<>());
    private static Toast toast;
    private static long triedAgain;

    private SonoraKeys() {
    }

    /** Puts itself in front of the activity, which the window hands its key presses to. */
    static void install(Activity activity) {
        Window window = activity.getWindow();
        Window.Callback original = window.getCallback();
        if (original == null || !wrapped.add(window)) return;
        window.setCallback((Window.Callback) Proxy.newProxyInstance(
                Window.Callback.class.getClassLoader(), new Class<?>[]{Window.Callback.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("dispatchKeyEvent")
                            && handle(activity, (KeyEvent) args[0])) {
                        return true;
                    }
                    try {
                        return method.invoke(original, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
    }

    /** @return If the press was used for the PC, so the phone must not act on it. */
    static boolean handle(Context context, KeyEvent event) {
        int key = event.getKeyCode();
        if (key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN) return false;
        if (!Settings.SONORA_PC_VOLUME.get() || SonoraSync.INSTANCE.code() == null) return false;
        SonoraVolume pc = SonoraVolume.INSTANCE;
        if (pc.level() < 0) {
            // the press goes to the phone; look for the PC again for the next one
            long now = SystemClock.elapsedRealtime();
            if (now - triedAgain > 10_000) {
                triedAgain = now;
                pc.refresh(null);
            }
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int step = SeekBarPreference.clampToRange(Settings.SONORA_PC_VOLUME_STEP);
            Context app = context.getApplicationContext();
            pc.step(key == KeyEvent.KEYCODE_VOLUME_UP ? step : -step,
                    () -> Utils.runOnMainThread(() -> show(app)));
        }
        return true;
    }

    /** Replaces the last message, as a held button would otherwise queue dozens. */
    private static void show(Context context) {
        SonoraVolume pc = SonoraVolume.INSTANCE;
        String text = pc.level() < 0 ? pc.problem() : "PC volume " + pc.level() + "%";
        if (toast != null) toast.cancel();
        toast = Toast.makeText(context, text, Toast.LENGTH_SHORT);
        toast.show();
    }
}
