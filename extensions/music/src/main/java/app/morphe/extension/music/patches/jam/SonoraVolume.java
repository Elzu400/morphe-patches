package app.morphe.extension.music.patches.jam;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.music.settings.Settings;

/** Asks the helper script on the PC (sonora_pc.py) to change the volume of Sonora there. */
final class SonoraVolume {
    static final SonoraVolume INSTANCE = new SonoraVolume();

    private static final int PORT = 8377;

    private final ExecutorService thread = Executors.newSingleThreadExecutor();
    /** Steps not sent yet, so a held volume button does not queue up requests. */
    private final AtomicInteger steps = new AtomicInteger();
    /** 0 to 100, or -1 while the PC has not answered. */
    private volatile int level = -1;
    private volatile boolean muted;
    private volatile String problem = "Not connected yet";
    private String found;

    int level() {
        return level;
    }

    boolean muted() {
        return muted;
    }

    String problem() {
        return problem;
    }

    /** @param done runs on a background thread after the PC has answered or failed. */
    void refresh(Runnable done) {
        thread.execute(() -> {
            send("get");
            if (done != null) done.run();
        });
    }

    void step(int amount, Runnable done) {
        steps.addAndGet(amount);
        thread.execute(() -> {
            int pending = steps.getAndSet(0);
            if (pending == 0) return;
            send("step " + Math.max(-100, Math.min(100, pending)));
            if (done != null) done.run();
        });
    }

    void set(int value) {
        thread.execute(() -> send("set " + Math.max(0, Math.min(100, value))));
    }

    void toggleMute() {
        thread.execute(() -> send("mute toggle"));
    }

    private void send(String command) {
        String key = Settings.SONORA_PC_KEY.get().trim();
        if (key.isEmpty()) {
            fail("Enter the helper key in Morphe settings");
            return;
        }
        String typed = Settings.SONORA_PC_ADDRESS.get().trim();
        String host = typed.isEmpty() ? found : typed;
        if (host == null) host = found = search();
        if (host == null) {
            fail("No PC found. Is sonora_pc.py running?");
            return;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, PORT), 2000);
            socket.setSoTimeout(12000);
            OutputStream out = socket.getOutputStream();
            out.write((key + " " + command + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            String reply = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.UTF_8)).readLine();
            if (reply == null) {
                fail("The PC sent no answer");
                return;
            }
            String[] words = reply.split(" ");
            if (words.length == 3 && words[0].equals("ok")) {
                level = Integer.parseInt(words[1]);
                muted = words[2].equals("on");
                problem = "";
            } else {
                fail(reply.startsWith("error ") ? reply.substring(6) : "Unreadable answer");
            }
        } catch (IOException | NumberFormatException e) {
            found = null; // the PC may have a new address
            fail("PC not reachable");
        }
    }

    private void fail(String why) {
        level = -1;
        problem = why;
    }

    /** Broadcasts on every network of the phone, which includes hotspot and USB tethering. */
    private static String search() {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            byte[] question = "sonora-pc?".getBytes(StandardCharsets.US_ASCII);
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp() || network.isLoopback()) continue;
                for (InterfaceAddress address : network.getInterfaceAddresses()) {
                    InetAddress broadcast = address.getBroadcast();
                    if (broadcast == null) continue;
                    try {
                        socket.send(new DatagramPacket(question, question.length, broadcast, PORT));
                    } catch (IOException ignored) {
                        // some networks refuse broadcasts
                    }
                }
            }
            socket.setSoTimeout(1500);
            byte[] data = new byte[32];
            while (true) {
                DatagramPacket answer = new DatagramPacket(data, data.length);
                socket.receive(answer);
                if (new String(data, 0, answer.getLength(), StandardCharsets.US_ASCII)
                        .equals("sonora-pc")) {
                    return answer.getAddress().getHostAddress();
                }
            }
        } catch (SocketTimeoutException e) {
            return null;
        } catch (IOException e) {
            return null;
        }
    }
}
