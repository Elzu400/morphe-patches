package app.morphe.extension.music.patches.jam;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;


/** A member of a Sonora Session that controls it and plays nothing. Runs on its own thread. */
final class SonoraClient {
    static final String OFFICIAL = "wss://sessions.sonorahq.org/ws";
    private static final String[] PROVIDERS = {"youtube", "spotify", "tidal", "deezer", "apple",
            "soundcloud", "subsonic", "jellyfin", "plex"};
    private static final int RETRIES = 8;

    interface Listener {
        /** A short status line. {@code over} means the client gave up. */
        void status(String text, boolean over);

        /** Whether this client is in the session right now. */
        void connected(boolean connected);

        /** Everyone in the session, this client included, whose id is {@code you}. */
        void members(List<Member> members, String you);

        /** A copy of what the session plays, safe to read from any thread. */
        void playback(SonoraPlayback playback, long clockOffset);
    }

    static final class Member {
        final String id;
        final String name;
        final boolean host;

        Member(String id, String name, boolean host) {
            this.id = id;
            this.name = name;
            this.host = host;
        }
    }

    interface Edit {
        /** Changes the playback, or returns false when there is nothing to send. */
        boolean apply(SonoraPlayback playback, Deque<JSONObject> history, long serverNow);
    }

    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
    private final Deque<JSONObject> history = new ArrayDeque<>();
    private final Deque<long[]> clock = new ArrayDeque<>();
    private final Listener listener;
    private final String url;

    private SonoraSocket socket;
    private ScheduledFuture<?> pinger;
    private SonoraPlayback playback;
    private String code;
    private String name;
    private String you;
    private long sent;
    private long echoed;
    private int attempts;
    private int unanswered;

    SonoraClient(String url, Listener listener) {
        this.url = url;
        this.listener = listener;
    }

    void join(String newCode, String asName) {
        thread.execute(() -> {
            drop(true);
            name = asName;
            if (!newCode.equals(code)) history.clear();
            code = newCode;
            attempts = 0;
            connect();
        });
    }

    void leave() {
        thread.execute(() -> {
            code = null;
            drop(true);
        });
    }

    void edit(Edit edit) {
        thread.execute(() -> {
            if (you == null) {
                listener.status("Not connected to a session", false);
                return;
            }
            SonoraPlayback next = playback == null ? new SonoraPlayback() : playback.copy();
            long now = serverNow();
            next.position = next.positionAt(now);
            next.at = now;
            if (!edit.apply(next, history, now)) return;
            try {
                long lead = next.playing ? oneWay() : 0;
                send(new JSONObject().put("type", "state").put("seq", ++sent)
                        .put("state", next.write(next.position + lead)));
                take(next);
            } catch (JSONException e) {
                listener.status("Could not send: " + e.getMessage(), false);
            }
        });
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    private long[] best() {
        long[] best = null;
        for (long[] reading : clock) if (best == null || reading[0] < best[0]) best = reading;
        return best;
    }

    private long offset() {
        long[] b = best();
        return b == null ? 0 : b[1];
    }

    private long oneWay() {
        long[] b = best();
        return b == null ? 0 : b[0] / 2;
    }

    private long serverNow() {
        return now() + offset();
    }

    private void publish() {
        if (playback != null) listener.playback(playback.copy(), offset());
    }

    private void send(JSONObject message) {
        if (socket != null) socket.send(message.toString());
    }

    private void drop(boolean politely) {
        if (pinger != null) pinger.cancel(false);
        if (socket != null) {
            if (politely && you != null) socket.send("{\"type\":\"leave\"}");
            socket.close();
        }
        socket = null;
        you = null;
        listener.connected(false);
        playback = null;
        sent = 0;
        echoed = 0;
        unanswered = 0;
        clock.clear();
    }

    private void connect() {
        listener.status("Connecting\u2026", false);
        SonoraSocket opening = new SonoraSocket(url, new SonoraSocket.Events() {
            @Override
            public void opened(SonoraSocket ws) {
                thread.execute(() -> {
                    if (ws != socket) return;
                    try {
                        JSONArray providers = new JSONArray();
                        for (String provider : PROVIDERS) providers.put(provider);
                        send(new JSONObject().put("type", "join").put("version", 1)
                                .put("code", code).put("name", name)
                                .put("image", JSONObject.NULL).put("providers", providers)
                                .put("provider", "youtube")
                                .put("features", new JSONArray().put("cross-provider")));
                        for (int i = 0; i < 5; i++) {
                            thread.schedule(() -> ping(ws), i * 150L, TimeUnit.MILLISECONDS);
                        }
                        pinger = thread.scheduleWithFixedDelay(() -> ping(ws), 5, 5, TimeUnit.SECONDS);
                    } catch (JSONException e) {
                        lost(ws);
                    }
                });
            }

            @Override
            public void message(SonoraSocket ws, String text) {
                thread.execute(() -> {
                    if (ws != socket) return;
                    try {
                        handle(new JSONObject(text));
                    } catch (JSONException e) {
                        listener.status("Unreadable reply from the server", false);
                    }
                });
            }

            @Override
            public void closed(SonoraSocket ws) {
                thread.execute(() -> lost(ws));
            }
        });
        socket = opening;
        opening.start();
    }

    private void ping(SonoraSocket ws) {
        if (ws != socket) return;
        if (++unanswered > 8) {
            lost(ws);
            return;
        }
        try {
            send(new JSONObject().put("type", "ping").put("t", now()));
        } catch (JSONException e) {
            lost(ws);
        }
    }

    private void lost(SonoraSocket ws) {
        if (ws != socket) return;
        drop(false);
        if (code == null) return;
        if (++attempts > RETRIES) {
            end("Could not reach the session server");
            return;
        }
        listener.status("Connection lost, retrying\u2026", false);
        String retrying = code;
        thread.schedule(() -> {
            if (retrying.equals(code) && socket == null) connect();
        }, Math.min(15, attempts * 2), TimeUnit.SECONDS);
    }

    private void end(String why) {
        code = null;
        drop(false);
        listener.status(why, true);
    }

    private void handle(JSONObject reply) throws JSONException {
        unanswered = 0;
        switch (reply.getString("type")) {
            case "joined": {
                you = reply.getString("you");
                attempts = 0;
                listener.status("Connected to " + code, false);
                listener.connected(true);
                members(reply);
                JSONObject state = reply.optJSONObject("state");
                if (state != null) take(SonoraPlayback.read(state));
                break;
            }
            case "members":
                members(reply);
                break;
            case "state": {
                if (reply.getString("by").equals(you)) {
                    echoed = Math.max(echoed, reply.getLong("seq"));
                } else if (echoed < sent) {
                    break; // older than our own change
                }
                take(SonoraPlayback.read(reply.getJSONObject("state")));
                break;
            }
            case "pong": {
                long trip = now() - reply.getLong("t");
                clock.add(new long[]{trip, reply.getLong("now") + trip / 2 - now()});
                if (clock.size() > 8) clock.remove();
                publish();
                break;
            }
            case "ended":
                end("The host ended the session");
                break;
            case "kicked":
                end("The host removed you");
                break;
            case "error": {
                String reason = reply.optString("reason");
                if (you == null) end(reason.equals("not_found")
                        ? "No session has that code" : "The server refused: " + reason);
                else listener.status("Server error: " + reason, false);
                break;
            }
            default:
                break;
        }
    }

    private void members(JSONObject reply) throws JSONException {
        JSONArray list = reply.optJSONArray("members");
        List<Member> members = new ArrayList<>();
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject member = list.getJSONObject(i);
            members.add(new Member(member.optString("id"), member.optString("name", "Someone"),
                    member.optBoolean("host")));
        }
        listener.members(members, you);
    }

    private void take(SonoraPlayback next) {
        if (playback != null && playback.track != null
                && !SonoraPlayback.id(playback.track).equals(SonoraPlayback.id(next.track))) {
            // a step back is our own "previous", which must not be remembered again
            JSONObject last = history.peek();
            if (last != null && SonoraPlayback.id(last).equals(SonoraPlayback.id(next.track))) history.pop();
            else history.push(playback.track);
            while (history.size() > 50) history.removeLast();
        }
        playback = next;
        publish();
    }
}
