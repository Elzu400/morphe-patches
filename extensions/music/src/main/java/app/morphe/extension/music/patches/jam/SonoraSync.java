package app.morphe.extension.music.patches.jam;

import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Keeps YouTube Music and a Sonora Session in step: what the user does here is sent, and what
 * others do is applied here. Playback is read and driven through the Jam patch's hooks.
 */
final class SonoraSync implements SonoraClient.Listener {
    private static final long TICK = 500;
    private static final long DRIFT = 2500;

    static final SonoraSync INSTANCE = new SonoraSync();

    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
    private final SonoraClient client = new SonoraClient(SonoraClient.OFFICIAL, this);
    private volatile SonoraPlayback shared;
    private volatile long clockOffset;
    private volatile String status = "";
    private volatile String code;
    private ScheduledFuture<?> ticking;

    // what the phone's player did at the previous tick; all used on "thread" only
    private String video;
    private boolean playing;
    private long position;
    private long duration;
    private long sampled;
    private long quietUntil;
    private long commandedUntil;
    private boolean synced;
    private String failed;

    String code() {
        return code;
    }

    String status() {
        return status;
    }

    void join(String newCode) {
        code = newCode;
        status = "Connecting\u2026";
        thread.execute(() -> {
            reset();
            client.join(newCode);
            if (ticking == null) {
                ticking = thread.scheduleWithFixedDelay(this::tick, TICK, TICK,
                        TimeUnit.MILLISECONDS);
            }
        });
    }

    void leave() {
        code = null;
        status = "";
        thread.execute(() -> {
            client.leave();
            if (ticking != null) ticking.cancel(false);
            ticking = null;
            reset();
        });
    }

    private void reset() {
        shared = null;
        video = null;
        synced = false;
        failed = null;
        quietUntil = 0;
        commandedUntil = 0;
    }

    @Override
    public void status(String text, boolean over) {
        status = text;
        if (over) {
            leave();
            status = text;
            toast(text);
        }
    }

    @Override
    public void playback(SonoraPlayback playback, long offset) {
        shared = playback;
        clockOffset = offset;
    }

    private static void toast(String text) {
        Utils.runOnMainThread(() -> Utils.showToastShort("Sonora: " + text));
    }

    private void tick() {
        if (code == null) return;
        try {
            JSONObject now = JamClock.snapshot();
            String current = now.optString("videoId");
            if (current.isEmpty() || !now.has("duration")) {
                status = "Play any song to start syncing";
                return;
            }
            long time = SystemClock.elapsedRealtime();
            int state = playerState();
            // wait out buffering and skipping, which are neither playing nor paused
            if (state == PlaybackState.STATE_BUFFERING || state == PlaybackState.STATE_CONNECTING
                    || state == PlaybackState.STATE_SKIPPING_TO_NEXT
                    || state == PlaybackState.STATE_SKIPPING_TO_PREVIOUS
                    || state == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM) {
                return;
            }
            boolean isPlaying = now.getBoolean("playing");
            long at = now.getLong("position");
            boolean changed = video != null && !video.equals(current);
            boolean ended = changed && duration > 0
                    && position + (time - sampled) > duration - 3000;
            boolean toggled = video != null && !changed && isPlaying != playing;
            boolean sought = video != null && !changed && playing && isPlaying
                    && Math.abs(at - position - (time - sampled)) > DRIFT;
            boolean byUser = synced && ((toggled && time > commandedUntil)
                    || (time > quietUntil && ((changed && !ended) || sought)));
            video = current;
            playing = isPlaying;
            position = at;
            duration = now.getLong("duration");
            sampled = time;
            if (byUser) send(current, playing, at, changed);
            else if (time > quietUntil) follow(current, isPlaying, at);
        } catch (Exception error) {
            status = String.valueOf(error.getMessage());
            quietUntil = SystemClock.elapsedRealtime() + 3000;
            Logger.printInfo(() -> "Sonora sync failed", error);
        }
    }

    /** Publishes what the user just did on the phone. */
    private void send(String current, boolean isPlaying, long at, boolean newTrack)
            throws Exception {
        JSONObject[] tracks = newTrack ? localQueue(current) : null;
        client.edit((p, history, serverNow) -> {
            boolean other = !SonoraPlayback.id(p.track).equals(current);
            if (other) {
                if (tracks == null || tracks.length == 0) return false;
                p.track = tracks[0];
                p.upcoming.clear();
                for (int i = 1; i < tracks.length; i++) {
                    p.upcoming.add(new SonoraPlayback.Entry(tracks[i], false));
                }
            }
            p.playing = isPlaying;
            p.position = at;
            return true;
        });
        // the phone's queue can lag behind a new song
        if (newTrack) quietUntil = SystemClock.elapsedRealtime() + 1500;
    }

    private void follow(String current, boolean isPlaying, long at) throws Exception {
        SonoraPlayback target = shared;
        if (target == null || target.track == null) {
            synced = true;
            return;
        }
        String wanted = SonoraPlayback.id(target.track);
        long goal = target.positionAt(System.nanoTime() / 1_000_000 + clockOffset);
        if (!wanted.equals(current)) {
            if (!wanted.matches("[A-Za-z0-9_-]{11}")) {
                status = "Not a YouTube song. Set Sonora on the PC to YouTube Music.";
                return;
            }
            if (wanted.equals(failed)) return;
            status = "Loading " + target.track.optString("name");
            try {
                load(wanted);
            } catch (Exception error) {
                failed = wanted;
                throw error;
            }
            quietUntil = SystemClock.elapsedRealtime() + 3000;
            commandedUntil = quietUntil;
            return;
        }
        failed = null;
        status = "Listening along";
        if (target.playing != isPlaying) {
            // a song that has finished waits for the host to move on
            if (target.playing && goal > duration - 1500) return;
            JamClock.setHostPlaying(current, currentItemId(), target.playing);
            quietUntil = SystemClock.elapsedRealtime() + 1500;
            commandedUntil = quietUntil;
        } else if (Math.abs(goal - at) > DRIFT && goal < duration - 1500) {
            JamClock.seekHost(current, Math.max(0, goal));
            quietUntil = SystemClock.elapsedRealtime() + 2000;
        } else {
            synced = true;
            return;
        }
        video = null; // our own change must not read as the user's
    }

    /** Jam keeps the player's controller to itself; its snapshot cannot tell pause from buffering. */
    private static int playerState() throws ReflectiveOperationException {
        Field field = JamClock.class.getDeclaredField("controller");
        field.setAccessible(true);
        MediaController controller = (MediaController) field.get(null);
        PlaybackState state = controller == null ? null : controller.getPlaybackState();
        return state == null ? PlaybackState.STATE_NONE : state.getState();
    }

    private static <T> T onQueue(QueueTask<T> work) throws Exception {
        YouTubeMusicBridge.QueueAccess access = YouTubeMusicBridge.access();
        FutureTask<T> task = new FutureTask<>(() -> work.run(access));
        access.patch_jamExecutor().execute(task);
        try {
            return task.get(8, TimeUnit.SECONDS);
        } finally {
            task.cancel(false);
        }
    }

    private interface QueueTask<T> {
        T run(YouTubeMusicBridge.QueueAccess access) throws Exception;
    }

    private static long currentItemId() throws Exception {
        return onQueue(a -> a.patch_jamItemId(a.patch_jamItems()[a.patch_jamCurrent()]));
    }

    /** The queue item holding the video, looking from the current song onwards, or -1. */
    private static long find(String wanted) throws Exception {
        return onQueue(a -> {
            Object[] items = a.patch_jamItems();
            for (int i = Math.max(0, a.patch_jamCurrent()); i < items.length; i++) {
                if (wanted.equals(a.patch_jamVideoId(items[i]))) return a.patch_jamItemId(items[i]);
            }
            return -1L;
        });
    }

    private void load(String wanted) throws Exception {
        long item = find(wanted);
        if (item == -1) {
            byte[] command = QueueCommand.encode(wanted, true);
            onQueue(a -> {
                // the ticket tells Jam this is not a tap it should intercept
                JamCompletion.begin();
                try {
                    a.patch_jamEnqueue(command);
                } finally {
                    JamCompletion.end();
                }
                return null;
            });
            for (int i = 0; i < 40 && item == -1; i++) {
                Thread.sleep(200);
                item = find(wanted);
            }
        }
        if (item == -1) throw new IllegalStateException("Could not load the song");
        video = null;
        JamClock.playHost(item);
    }

    /** The playing song and what follows it, as session tracks. */
    private static JSONObject[] localQueue(String current) throws Exception {
        long length = JamClock.snapshot().optLong("duration");
        return onQueue(a -> {
            Object[] items = a.patch_jamItems();
            int from = a.patch_jamCurrent();
            if (from < 0 || from >= items.length
                    || !current.equals(a.patch_jamVideoId(items[from]))) {
                return new JSONObject[0];
            }
            JSONObject[] tracks = new JSONObject[Math.min(21, items.length - from)];
            for (int i = 0; i < tracks.length; i++) {
                Object item = items[from + i];
                tracks[i] = track(a.patch_jamVideoId(item), a.patch_jamTitle(item),
                        a.patch_jamArtist(item), i == 0 ? length : 0);
            }
            return tracks;
        });
    }

    private static JSONObject track(String id, String title, String artist, long length)
            throws JSONException {
        String name = title == null ? id : title;
        String by = artist == null ? "" : artist;
        return new JSONObject()
                .put("id", id)
                .put("name", name)
                .put("playable", true)
                .put("artists", by)
                .put("artist_refs", new JSONArray().put(new JSONObject().put("name", by)))
                .put("album", "")
                .put("cover", "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg")
                .put("duration", new JSONObject().put("secs", length / 1000).put("nanos", 0))
                .put("provider", "youtube");
    }
}
