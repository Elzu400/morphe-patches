package app.morphe.extension.music.patches.jam;

import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.settings.preference.SeekBarPreference;
import app.morphe.extension.shared.Utils;

/**
 * Keeps YouTube Music and a Sonora Session in step: what the user does here is sent, and what
 * others do is applied here. Playback is read and driven through the Jam patch's hooks.
 */
final class SonoraSync implements SonoraClient.Listener {
    private static final long TICK = 500;
    private static final long DRIFT = 2500;
    /** Drift corrected with tight sync on, and how often at most. */
    private static final long FINE_DRIFT = 400;
    private static final long FINE_WAIT = 8000;
    private static final long FADE = 20_000;

    static final SonoraSync INSTANCE = new SonoraSync();

    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
    private final SonoraClient client = new SonoraClient(SonoraClient.OFFICIAL, this);
    private volatile SonoraPlayback shared;
    private volatile long clockOffset;
    private volatile String status = "";
    private volatile String code;
    private volatile boolean connected;
    private volatile List<SonoraClient.Member> members = Collections.emptyList();
    private volatile String you = "";
    /** When the sleep timer pauses the session, in elapsedRealtime, or 0. */
    private volatile long sleepAt;
    private volatile int sleepMinutes;
    private volatile Runnable observer;
    private ScheduledFuture<?> ticking;

    // others in the session by id, to tell who came and went
    private Map<String, String> others;
    private boolean remembered;
    // the volume of the PC before the sleep timer faded it, or -1
    private int pcBeforeFade = -1;
    private long nextPcFade;
    // how precisely the phone follows
    private long appliedOffset;
    private long nextFineSeek;
    private long seekLag;
    private boolean measureSeek;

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

    // the queue: what the phone held last tick, and how to treat its next changes
    private String queueSong;
    private List<String> seenQueue;
    private long queueReadyAt;
    private boolean publishQueue;
    private final Set<String> unloadable = new HashSet<>();

    String code() {
        return code;
    }

    String status() {
        return status;
    }

    boolean connected() {
        return connected;
    }

    List<SonoraClient.Member> members() {
        return members;
    }

    String you() {
        return you;
    }

    /** Milliseconds until the sleep timer pauses the session, or 0 when it is off. */
    long sleepLeft() {
        long at = sleepAt;
        return at == 0 ? 0 : Math.max(1, at - SystemClock.elapsedRealtime());
    }

    /** Runs on the main thread when the code or the connection changes. */
    void observe(Runnable changed) {
        observer = changed;
        changed();
    }

    private void changed() {
        Runnable current = observer;
        if (current != null) Utils.runOnMainThread(current);
    }

    /** The length the running sleep timer was set to, or 0 when it is off. */
    int sleepMinutes() {
        return sleepAt == 0 ? 0 : sleepMinutes;
    }

    void setSleep(int minutes) {
        sleepMinutes = minutes;
        sleepAt = minutes <= 0 ? 0 : SystemClock.elapsedRealtime() + minutes * 60_000L;
        thread.execute(this::endFade);
    }

    void join(String newCode) {
        code = newCode;
        status = "Connecting\u2026";
        changed();
        thread.execute(() -> {
            reset();
            others = null;
            remembered = false;
            String name = Settings.SONORA_NAME.get().trim();
            client.join(newCode, name.isEmpty() ? "YouTube Music" : name);
            if (ticking == null) {
                ticking = thread.scheduleWithFixedDelay(this::tick, TICK, TICK,
                        TimeUnit.MILLISECONDS);
            }
        });
    }

    void leave() {
        code = null;
        status = "";
        changed();
        thread.execute(() -> {
            client.leave();
            if (ticking != null) ticking.cancel(false);
            ticking = null;
            // a phone that was silent must not start blaring
            if (SonoraAudio.isSilent()) {
                pausePhone();
                sleepQuietly(400);
            }
            SonoraAudio.setSilent(false);
            sleepAt = 0;
            endFade();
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
        queueSong = null;
        seenQueue = null;
        publishQueue = false;
        unloadable.clear();
        members = Collections.emptyList();
        appliedOffset = 0;
        nextFineSeek = 0;
        measureSeek = false;
    }

    @Override
    public void status(String text, boolean over) {
        status = text;
        if (over) {
            leave();
            changed();
            status = text;
            toast(text);
        }
    }

    @Override
    public void connected(boolean value) {
        boolean was = connected;
        connected = value;
        if (value) {
            if (!remembered && code != null) {
                remembered = true;
                Settings.SONORA_LAST_CODE.save(
                        Settings.SONORA_REMEMBER_CODE.get() ? code : "");
            }
            if (Settings.SONORA_PC_VOLUME.get()) SonoraVolume.INSTANCE.refresh(null);
        } else {
            members = Collections.emptyList();
        }
        if (was != value) changed();
    }

    @Override
    public void members(List<SonoraClient.Member> list, String id) {
        you = id == null ? "" : id;
        members = list;
        Map<String, String> now = new LinkedHashMap<>();
        for (SonoraClient.Member member : list) {
            if (!member.id.equals(you)) now.put(member.id, member.name);
        }
        Map<String, String> before = others;
        others = now;
        // the first list is who was already there; callbacks all come from the client's thread
        if (before == null || !Settings.SONORA_MEMBER_MESSAGES.get()) return;
        for (Map.Entry<String, String> member : now.entrySet()) {
            if (!before.containsKey(member.getKey())) toast(member.getValue() + " joined");
        }
        for (Map.Entry<String, String> member : before.entrySet()) {
            if (!now.containsKey(member.getKey())) toast(member.getValue() + " left");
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
            // silent from the first connection on, and kept so while reconnecting
            boolean remote = Settings.SONORA_REMOTE_MODE.get();
            if (!remote) SonoraAudio.setSilent(false);
            else if (connected) SonoraAudio.setSilent(true);
            sleepTick(SystemClock.elapsedRealtime());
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
            if (synced) syncQueue(current);
        } catch (Exception error) {
            status = String.valueOf(error.getMessage());
            quietUntil = SystemClock.elapsedRealtime() + 3000;
            Logger.printInfo(() -> "Sonora sync failed", error);
        }
    }

    /** Publishes what the user just did on the phone. */
    private void send(String current, boolean isPlaying, long at, boolean newTrack)
            throws Exception {
        JSONObject song = null;
        if (newTrack) {
            // the queue can lag a moment behind the player
            Local local = localQueue(current);
            for (int i = 0; i < 10 && local == null; i++) {
                Thread.sleep(200);
                local = localQueue(current);
            }
            song = local == null ? track(current, current, "", 0) : local.playing;
            // a song from the queue is a skip; anything else brings a queue of its own
            SonoraPlayback target = shared;
            publishQueue = target == null || !ids(target).contains(current);
        }
        JSONObject chosen = song;
        long offset = offset();
        client.edit((p, history, serverNow) -> {
            if (!SonoraPlayback.id(p.track).equals(current)) {
                if (chosen == null) return false;
                int index = ids(p).indexOf(current);
                if (index < 0 || !p.jumpTo(index, current)) p.track = chosen;
            }
            p.playing = isPlaying;
            p.position = Math.max(0, at - offset);
            return true;
        });
        // the phone's queue can lag behind a new song
        if (newTrack) quietUntil = SystemClock.elapsedRealtime() + 1500;
    }

    private static List<String> ids(SonoraPlayback playback) {
        List<String> ids = new ArrayList<>();
        for (SonoraPlayback.Entry entry : playback.upcoming) {
            ids.add(SonoraPlayback.id(entry.track));
        }
        return ids;
    }

    /**
     * Keeps the songs after the playing one the same on both sides. One song is loaded per tick,
     * as each takes a request.
     */
    private void syncQueue(String current) throws Exception {
        SonoraPlayback target = shared;
        if (target == null || !current.equals(SonoraPlayback.id(target.track))) return;
        Local local = localQueue(current);
        if (local == null) return;
        long time = SystemClock.elapsedRealtime();
        if (!current.equals(queueSong)) {
            queueSong = current;
            seenQueue = null;
            // YouTube Music fills its queue for a while after a song changes
            queueReadyAt = time + 3000;
        }
        boolean settled = time >= queueReadyAt;
        if (publishQueue) {
            if (!settled) return;
            publishQueue = false;
            client.edit((p, history, serverNow) -> {
                List<SonoraPlayback.Entry> next = new ArrayList<>();
                for (String id : local.ids) {
                    int old = ids(p).indexOf(id);
                    next.add(old >= 0 ? p.upcoming.get(old)
                            : new SonoraPlayback.Entry(local.tracks.get(id), false));
                }
                p.upcoming.clear();
                p.upcoming.addAll(next);
                return true;
            });
            seenQueue = local.ids;
            return;
        }
        if (settled && seenQueue != null && !local.ids.equals(seenQueue)) {
            List<String> before = seenQueue;
            client.edit((p, history, serverNow) -> {
                List<SonoraPlayback.Entry> next = SonoraQueue.merge(p.upcoming, before, local.ids,
                        id -> new SonoraPlayback.Entry(local.tracks.get(id), true));
                p.upcoming.clear();
                p.upcoming.addAll(next);
                return true;
            });
            seenQueue = local.ids;
            return;
        }
        List<String> wanted = new ArrayList<>();
        List<Boolean> queued = new ArrayList<>();
        for (SonoraPlayback.Entry entry : target.upcoming) {
            String id = SonoraPlayback.id(entry.track);
            if (id.matches("[A-Za-z0-9_-]{11}") && !unloadable.contains(id)) {
                wanted.add(id);
                queued.add(entry.queued);
            }
        }
        List<String> desired = SonoraQueue.desired(wanted, queued, local.ids);
        if (!desired.equals(local.ids)) {
            arrange(desired);
            Local after = localQueue(current);
            seenQueue = after == null ? null : after.ids;
        } else {
            seenQueue = local.ids;
        }
    }

    /** Removes what should not be queued, loads one missing song and puts the rest in order. */
    private void arrange(List<String> desired) throws Exception {
        List<String> missing = onQueue(a -> {
            Object[] items = a.patch_jamItems();
            List<String> left = new ArrayList<>(desired);
            List<Integer> extra = new ArrayList<>();
            for (int i = a.patch_jamCurrent() + 1; i < items.length; i++) {
                if (!left.remove(a.patch_jamVideoId(items[i]))) extra.add(i);
            }
            for (int i = extra.size() - 1; i >= 0; i--) a.patch_jamRemoveFrom(0, extra.get(i));
            return left;
        });
        if (!missing.isEmpty()) {
            status = "Syncing queue, " + missing.size() + " to go";
            String id = missing.get(0);
            if (!enqueue(id, false)) unloadable.add(id);
        }
        onQueue(a -> {
            int place = a.patch_jamCurrent() + 1;
            for (String id : desired) {
                Object[] items = a.patch_jamItems();
                for (int i = place; i < items.length; i++) {
                    if (!id.equals(a.patch_jamVideoId(items[i]))) continue;
                    if (i != place) a.patch_jamMoveFrom(0, i, place);
                    place++;
                    break;
                }
            }
            return null;
        });
    }

    /** Asks YouTube Music for the song and waits until it is in the queue. */
    private static boolean enqueue(String id, boolean next) throws Exception {
        int before = count(id);
        byte[] command = QueueCommand.encode(id, next);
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
        for (int i = 0; i < 40; i++) {
            Thread.sleep(200);
            if (count(id) > before) return true;
        }
        return false;
    }

    private static int count(String id) throws Exception {
        return onQueue(a -> {
            int count = 0;
            for (Object item : a.patch_jamItems()) {
                if (id.equals(a.patch_jamVideoId(item))) count++;
            }
            return count;
        });
    }

    private void follow(String current, boolean isPlaying, long at) throws Exception {
        SonoraPlayback target = shared;
        if (target == null || target.track == null) {
            synced = true;
            return;
        }
        String wanted = SonoraPlayback.id(target.track);
        long offset = offset();
        long goal = Math.max(0,
                target.positionAt(System.nanoTime() / 1_000_000 + clockOffset) + offset);
        if (!wanted.equals(current)) {
            // near a song's end one side moves to the next a moment before the other
            List<String> upcoming = ids(target);
            if (!upcoming.isEmpty() && current.equals(upcoming.get(0))
                    && goal > SonoraPlayback.duration(target.track) - 4000) {
                return;
            }
            if (!wanted.matches("[A-Za-z0-9_-]{11}")) {
                status = "Not a YouTube song. Set Sonora on the PC to YouTube Music.";
                return;
            }
            if (wanted.equals(failed)) return;
            publishQueue = false; // the session moved on first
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
        status = SonoraAudio.isSilent() ? "Controlling the session" : "Listening along";
        if (target.playing != isPlaying) {
            // a song that has finished waits for the host to move on
            if (target.playing && goal > duration - 1500) return;
            JamClock.setHostPlaying(current, currentItemId(), target.playing);
            quietUntil = SystemClock.elapsedRealtime() + 1500;
            commandedUntil = quietUntil;
        } else {
            long time = SystemClock.elapsedRealtime();
            long error = goal - at;
            // how far behind the last seek landed, to aim further ahead next time
            if (measureSeek && target.playing && Math.abs(error) < DRIFT) {
                seekLag = Math.max(0, Math.min(1500, seekLag + error));
            }
            measureSeek = false;
            boolean moved = target.playing && offset != appliedOffset && Math.abs(error) > 150;
            boolean fine = target.playing && Settings.SONORA_TIGHT_SYNC.get()
                    && Math.abs(error) > FINE_DRIFT && time > nextFineSeek;
            if (target.playing) appliedOffset = offset;
            if ((moved || fine || Math.abs(error) > DRIFT) && goal < duration - 1500) {
                JamClock.seekHost(current, goal + (target.playing ? seekLag : 0));
                quietUntil = time + 2000;
                nextFineSeek = time + FINE_WAIT;
                measureSeek = target.playing;
            } else {
                synced = true;
                return;
            }
        }
        video = null; // our own change must not read as the user's
    }

    /** How far ahead of the session the phone should play. Nobody hears a silent phone. */
    private static long offset() {
        return SonoraAudio.isSilent()
                ? 0 : SeekBarPreference.clampToRange(Settings.SONORA_SYNC_OFFSET);
    }

    /** Fades out over the last seconds of the sleep timer, then pauses everyone. */
    private void sleepTick(long time) throws Exception {
        long at = sleepAt;
        if (at == 0 || at - time > FADE) return;
        long left = Math.max(0, at - time);
        float level = left / (float) FADE;
        SonoraAudio.setFade(level);
        SonoraVolume pc = SonoraVolume.INSTANCE;
        if (pcBeforeFade < 0 && Settings.SONORA_PC_VOLUME.get()) pcBeforeFade = pc.level();
        if (pcBeforeFade >= 0 && time >= nextPcFade) {
            pc.set(Math.round(pcBeforeFade * level));
            nextPcFade = time + 2000;
        }
        if (left > 0) return;
        client.edit((p, history, serverNow) -> {
            if (!p.playing) return false;
            p.playing = false;
            return true;
        });
        pausePhone();
        sleepAt = 0;
        // let both sides stop before the volume comes back
        sleepQuietly(1500);
        endFade();
    }

    private void endFade() {
        SonoraAudio.setFade(1);
        if (pcBeforeFade >= 0) SonoraVolume.INSTANCE.set(pcBeforeFade);
        pcBeforeFade = -1;
        nextPcFade = 0;
    }

    /** Pauses the phone without that reading as something the user did. */
    private void pausePhone() {
        try {
            JSONObject now = JamClock.snapshot();
            String id = now.optString("videoId");
            if (id.isEmpty() || !now.optBoolean("playing")) return;
            JamClock.setHostPlaying(id, currentItemId(), false);
            quietUntil = SystemClock.elapsedRealtime() + 3000;
            commandedUntil = quietUntil;
            video = null;
        } catch (Exception error) {
            Logger.printInfo(() -> "Sonora could not pause", error);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
        if (item == -1 && enqueue(wanted, true)) item = find(wanted);
        if (item == -1) throw new IllegalStateException("Could not load the song");
        video = null;
        JamClock.playHost(item);
    }

    private static final class Local {
        JSONObject playing;
        final List<String> ids = new ArrayList<>();
        final Map<String, JSONObject> tracks = new HashMap<>();
    }

    /** The playing song and what follows it, or null while the queue lags behind the player. */
    private static Local localQueue(String current) throws Exception {
        long length = JamClock.snapshot().optLong("duration");
        return onQueue(a -> {
            Object[] items = a.patch_jamItems();
            int from = a.patch_jamCurrent();
            if (from < 0 || from >= items.length
                    || !current.equals(a.patch_jamVideoId(items[from]))) {
                return null;
            }
            Local local = new Local();
            local.playing = track(current, a.patch_jamTitle(items[from]),
                    a.patch_jamArtist(items[from]), length);
            for (int i = from + 1; i < items.length && local.ids.size() < 100; i++) {
                String id = a.patch_jamVideoId(items[i]);
                local.ids.add(id);
                local.tracks.put(id,
                        track(id, a.patch_jamTitle(items[i]), a.patch_jamArtist(items[i]), 0));
            }
            return local;
        });
    }

    private static JSONObject track(String id, String title, String artist, long length)
{
        String name = title == null ? id : title;
        String by = artist == null ? "" : artist;
        try {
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
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
