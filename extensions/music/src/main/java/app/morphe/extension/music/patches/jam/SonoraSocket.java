package app.morphe.extension.music.patches.jam;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** A small WebSocket client for text messages, as YouTube Music ships none we can call. */
final class SonoraSocket {
    interface Events {
        void opened(SonoraSocket socket);

        void message(SonoraSocket socket, String text);

        void closed(SonoraSocket socket);
    }

    private static final int LIMIT = 4 * 1024 * 1024;

    private final SecureRandom random = new SecureRandom();
    private final ExecutorService writing = Executors.newSingleThreadExecutor();
    private final URI uri;
    private final Events events;
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean closing;

    SonoraSocket(String url, Events events) {
        this.uri = URI.create(url);
        this.events = events;
    }

    void start() {
        new Thread(this::read, "sonora-socket").start();
    }

    void send(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        writing.execute(() -> write(1, data));
    }

    void close() {
        closing = true;
        writing.execute(() -> {
            write(8, new byte[0]);
            shut();
        });
        writing.shutdown();
    }

    private void shut() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
    }

    private synchronized void write(int opcode, byte[] data) {
        OutputStream stream = out;
        if (stream == null) return;
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        if (data.length < 126) {
            frame.write(0x80 | data.length);
        } else if (data.length < 65536) {
            frame.write(0x80 | 126);
            frame.write(data.length >>> 8);
            frame.write(data.length);
        } else {
            frame.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                frame.write((int) ((long) data.length >>> shift));
            }
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        frame.write(mask, 0, 4);
        for (int i = 0; i < data.length; i++) frame.write(data[i] ^ mask[i % 4]);
        try {
            stream.write(frame.toByteArray());
            stream.flush();
        } catch (IOException e) {
            shut();
        }
    }

    private Socket open() throws IOException {
        boolean secure = uri.getScheme().equals("wss");
        int port = uri.getPort() > 0 ? uri.getPort() : secure ? 443 : 80;
        Socket plain = new Socket();
        socket = plain;
        plain.connect(new InetSocketAddress(uri.getHost(), port), 10_000);
        if (!secure) return plain;
        SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                .createSocket(plain, uri.getHost(), port, true);
        SSLParameters parameters = tls.getSSLParameters();
        // without this a raw TLS socket accepts a certificate for any host
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        tls.setSSLParameters(parameters);
        tls.startHandshake();
        return tls;
    }

    private void read() {
        try {
            socket = open();
            socket.setSoTimeout(60_000);
            byte[] nonce = new byte[16];
            random.nextBytes(nonce);
            String key = java.util.Base64.getEncoder().encodeToString(nonce);
            out = socket.getOutputStream();
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                    ? "/" : uri.getRawPath();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + uri.getHost()
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                    + "\r\nSec-WebSocket-Version: 13\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            DataInputStream in =
                    new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            if (!line(in).contains(" 101")) throw new IOException("Upgrade refused");
            while (!line(in).isEmpty()) {
                // the remaining headers are not needed
            }
            if (closing) return;
            events.opened(this);
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (!closing) {
                int first = in.readUnsignedByte();
                int second = in.readUnsignedByte();
                long length = second & 0x7f;
                if (length == 126) length = in.readUnsignedShort();
                else if (length == 127) length = in.readLong();
                if (length < 0 || length + message.size() > LIMIT) throw new IOException("Too big");
                byte[] data = new byte[(int) length];
                in.readFully(data);
                int opcode = first & 0x0f;
                if (opcode == 8) break;
                if (opcode == 9) writing.execute(() -> write(10, data));
                if (opcode > 7) continue;
                message.write(data);
                if ((first & 0x80) != 0) {
                    events.message(this, new String(message.toByteArray(), StandardCharsets.UTF_8));
                    message.reset();
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // reported below
        } finally {
            shut();
            if (!closing) events.closed(this);
        }
    }

    private static String line(DataInputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c = in.readUnsignedByte(); c != '\n'; c = in.readUnsignedByte()) {
            if (c != '\r') line.append((char) c);
            if (line.length() > 8192) throw new IOException("Header too long");
        }
        return line.toString();
    }
}
