package app.morphe.extension.music.patches.jam;

import android.media.AudioTrack;

import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Turns the sound of the app down without touching the volume of the phone, for remote mode
 * and the fade of the sleep timer. The patch sends every AudioTrack call of the app through here.
 */
@SuppressWarnings("unused")
public final class SonoraAudio {
    /** The volume the app last asked for on each track. */
    private static final Map<AudioTrack, Float> tracks = new WeakHashMap<>();
    private static boolean silent;
    private static float fade = 1;

    private SonoraAudio() {
    }

    /** Injection point. Replaces AudioTrack.setVolume. */
    public static synchronized int setVolume(AudioTrack track, float volume) {
        tracks.put(track, volume);
        return track.setVolume(volume * gain());
    }

    /** Injection point. Replaces AudioTrack.play. */
    public static void play(AudioTrack track) {
        synchronized (SonoraAudio.class) {
            Float volume = tracks.get(track);
            if (volume == null) tracks.put(track, volume = 1f);
            if (gain() != 1) track.setVolume(volume * gain());
        }
        track.play();
    }

    static synchronized boolean isSilent() {
        return silent;
    }

    static synchronized void setSilent(boolean value) {
        if (silent == value) return;
        silent = value;
        apply();
    }

    static synchronized void setFade(float value) {
        float clamped = Math.max(0, Math.min(1, value));
        if (fade == clamped) return;
        fade = clamped;
        apply();
    }

    private static float gain() {
        return silent ? 0 : fade;
    }

    private static void apply() {
        for (Map.Entry<AudioTrack, Float> entry : new ArrayList<>(tracks.entrySet())) {
            AudioTrack track = entry.getKey();
            if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
                track.setVolume(entry.getValue() * gain());
            }
        }
    }
}
