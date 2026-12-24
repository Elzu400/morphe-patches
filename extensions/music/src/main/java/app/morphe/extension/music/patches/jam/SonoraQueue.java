package app.morphe.extension.music.patches.jam;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** How the session's upcoming songs and the phone's queue are brought together. */
final class SonoraQueue {
    /** How many songs of an album or playlist Sonora on the PC names at a time. */
    static final int WINDOW = 20;

    /**
     * Applies what the user changed here, from {@code before} to {@code after}, to the session's
     * list. Songs the phone never had stay where they were, and added songs count as queued by
     * hand, so the PC keeps the rest of its album or playlist.
     */
    static List<SonoraPlayback.Entry> merge(List<SonoraPlayback.Entry> session,
            List<String> before, List<String> after,
            Function<String, SonoraPlayback.Entry> added) {
        List<String> fresh = new ArrayList<>(after);
        List<String> removed = new ArrayList<>(before);
        for (String id : before) fresh.remove(id);
        for (String id : after) removed.remove(id);

        List<SonoraPlayback.Entry> pool = new ArrayList<>(session);
        for (String id : removed) take(pool, id);
        int lastShared = -1;
        for (int i = 0; i < after.size(); i++) {
            if (indexOf(pool, after.get(i)) >= 0) lastShared = i;
        }
        List<SonoraPlayback.Entry> result = new ArrayList<>();
        for (int i = 0; i < after.size(); i++) {
            String id = after.get(i);
            SonoraPlayback.Entry known = take(pool, id);
            boolean isNew = fresh.remove(id);
            if (known != null) result.add(known);
            // a song from past the shared part that was dragged up into it also counts
            else if (isNew || i < lastShared) result.add(added.apply(id));
        }
        // what is left was never on the phone: keep each after its old neighbour
        for (SonoraPlayback.Entry entry : pool) {
            int old = session.indexOf(entry);
            int at = 0;
            for (int i = old - 1; i >= 0; i--) {
                int there = result.indexOf(session.get(i));
                if (there >= 0) {
                    at = there + 1;
                    break;
                }
            }
            result.add(at, entry);
        }
        return result;
    }

    /**
     * What the phone's queue should hold after the playing song. {@code wanted} is the session's
     * list; when it names a full window, the phone's songs past it are left to play on.
     */
    static List<String> desired(List<String> wanted, List<Boolean> queued, List<String> phone) {
        List<String> result = new ArrayList<>(wanted);
        int shared = 0;
        String last = null;
        for (int i = 0; i < wanted.size(); i++) {
            if (!queued.get(i)) {
                shared++;
                last = wanted.get(i);
            }
        }
        if (shared >= WINDOW && phone.indexOf(last) >= 0) {
            List<String> tail =
                    new ArrayList<>(phone.subList(phone.indexOf(last) + 1, phone.size()));
            for (String id : wanted) tail.remove(id);
            result.addAll(tail);
        }
        return result;
    }

    private static int indexOf(List<SonoraPlayback.Entry> entries, String id) {
        for (int i = 0; i < entries.size(); i++) {
            if (SonoraPlayback.id(entries.get(i).track).equals(id)) return i;
        }
        return -1;
    }

    private static SonoraPlayback.Entry take(List<SonoraPlayback.Entry> entries, String id) {
        int index = indexOf(entries, id);
        return index < 0 ? null : entries.remove(index);
    }
}
