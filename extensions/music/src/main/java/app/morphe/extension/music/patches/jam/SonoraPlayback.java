package app.morphe.extension.music.patches.jam;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** What the session plays. Tracks are kept as the JSON they arrived in, so nothing gets lost. */
final class SonoraPlayback {
    static final int LIMIT = 100;

    static final class Entry {
        final JSONObject track;
        final boolean queued;

        Entry(JSONObject track, boolean queued) {
            this.track = track;
            this.queued = queued;
        }
    }

    JSONObject track;
    final List<Entry> upcoming = new ArrayList<>();
    boolean playing;
    long position;
    long at;

    static SonoraPlayback read(JSONObject state) throws JSONException {
        SonoraPlayback p = new SonoraPlayback();
        p.track = state.optJSONObject("track");
        JSONArray queued = state.optJSONArray("queued");
        List<Integer> marked = new ArrayList<>();
        for (int i = 0; queued != null && i < queued.length(); i++) marked.add(queued.getInt(i));
        JSONArray list = state.optJSONArray("upcoming");
        for (int i = 0; list != null && i < list.length(); i++) {
            p.upcoming.add(new Entry(list.getJSONObject(i), marked.contains(i)));
        }
        p.playing = state.getBoolean("playing");
        p.position = state.getLong("position");
        p.at = state.optLong("at");
        return p;
    }

    /** The message form. The server fills in "at" itself. */
    JSONObject write(long sentPosition) throws JSONException {
        JSONArray list = new JSONArray();
        JSONArray queued = new JSONArray();
        for (int i = 0; i < Math.min(upcoming.size(), LIMIT); i++) {
            list.put(upcoming.get(i).track);
            if (upcoming.get(i).queued) queued.put(i);
        }
        return new JSONObject()
                .put("track", track == null ? JSONObject.NULL : track)
                .put("upcoming", list)
                .put("queued", queued)
                .put("playing", playing)
                .put("position", sentPosition)
                .put("at", 0);
    }

    SonoraPlayback copy() {
        SonoraPlayback p = new SonoraPlayback();
        p.track = track;
        p.upcoming.addAll(upcoming);
        p.playing = playing;
        p.position = position;
        p.at = at;
        return p;
    }

    static String id(JSONObject track) {
        return track == null ? "" : track.optString("id");
    }

    static long duration(JSONObject track) {
        JSONObject d = track == null ? null : track.optJSONObject("duration");
        return d == null ? 0 : d.optLong("secs") * 1000 + d.optLong("nanos") / 1_000_000;
    }

    long positionAt(long serverNow) {
        long now = position + (playing ? Math.max(0, serverNow - at) : 0);
        long total = duration(track);
        return total > 0 ? Math.min(now, total) : now;
    }

    private void start(JSONObject next) {
        track = next;
        position = 0;
        playing = true;
    }

    void playNow(JSONObject next) {
        start(next);
    }

    void playNext(JSONObject next) {
        upcoming.add(0, new Entry(next, true));
    }

    /** After the other hand-queued songs, ahead of the rest of the album or playlist. */
    void enqueue(JSONObject next) {
        int i = 0;
        while (i < upcoming.size() && upcoming.get(i).queued) i++;
        upcoming.add(i, new Entry(next, true));
    }

    /** Skips to upcoming[index], if it still is the song the user tapped. */
    boolean jumpTo(int index, String id) {
        if (index >= upcoming.size() || !id(upcoming.get(index).track).equals(id)) return false;
        start(upcoming.get(index).track);
        upcoming.subList(0, index + 1).clear();
        return true;
    }

    boolean remove(int index, String id) {
        if (index >= upcoming.size() || !id(upcoming.get(index).track).equals(id)) return false;
        upcoming.remove(index);
        return true;
    }

    void back(JSONObject previous) {
        if (track != null) upcoming.add(0, new Entry(track, true));
        start(previous);
    }
}
