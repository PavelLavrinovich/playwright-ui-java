package dev.playwrightui;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Minimal RFC 6455 WebSocket server: handshake + text frames, no dependencies.
 * Enough for the Playwright test-server protocol (single client, JSON text frames).
 */
public class MiniWebSocketServer {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    public interface Connection {
        void send(String text);
        boolean isOpen();
    }

    private final ServerSocket serverSocket;
    private volatile Connection current;

    public MiniWebSocketServer(String host, int port, Consumer<Connection> onOpen,
                               MessageHandler onMessage) throws IOException {
        this.serverSocket = new ServerSocket(port, 50, java.net.InetAddress.getByName(host));
        Thread acceptThread = new Thread(() -> acceptLoop(onOpen, onMessage));
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public interface MessageHandler {
        void onMessage(Connection conn, String text);
    }

    public int getPort() {
        return serverSocket.getLocalPort();
    }

    private void acceptLoop(Consumer<Connection> onOpen, MessageHandler onMessage) {
        while (true) {
            try {
                Socket socket = serverSocket.accept();
                Thread t = new Thread(() -> handle(socket, onOpen, onMessage));
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handle(Socket socket, Consumer<Connection> onOpen, MessageHandler onMessage) {
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // --- HTTP upgrade handshake ---
            Map<String, String> headers = new HashMap<>();
            String line = readHttpLine(in);
            if (line == null) { socket.close(); return; }
            while ((line = readHttpLine(in)) != null && !line.isEmpty()) {
                int i = line.indexOf(':');
                if (i > 0)
                    headers.put(line.substring(0, i).trim().toLowerCase(), line.substring(i + 1).trim());
            }
            String key = headers.get("sec-websocket-key");
            if (key == null) { socket.close(); return; }
            String accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).getBytes(StandardCharsets.ISO_8859_1)));
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(response.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            Connection conn = new Connection() {
                final Object writeLock = new Object();
                volatile boolean open = true;
                @Override public void send(String text) {
                    synchronized (writeLock) {
                        try {
                            writeFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8));
                        } catch (IOException e) {
                            open = false;
                        }
                    }
                }
                @Override public boolean isOpen() { return open; }
            };
            current = conn;
            onOpen.accept(conn);

            // --- frame loop ---
            ByteArrayOutputStream fragmented = null;
            while (true) {
                int b0 = in.read();
                if (b0 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) len = readN(in, 2);
                else if (len == 127) len = readN(in, 8);
                byte[] mask = masked ? readBytes(in, 4) : null;
                byte[] payload = readBytes(in, (int) len);
                if (masked)
                    for (int i = 0; i < payload.length; i++)
                        payload[i] ^= mask[i % 4];

                switch (opcode) {
                    case 0x8: // close
                        writeFrame(out, 0x8, new byte[0]);
                        socket.close();
                        return;
                    case 0x9: // ping -> pong
                        writeFrame(out, 0xA, payload);
                        break;
                    case 0x1: // text
                    case 0x0: // continuation
                        if (opcode == 0x1) fragmented = new ByteArrayOutputStream();
                        fragmented.write(payload);
                        if (fin) {
                            onMessage.onMessage(conn, fragmented.toString(StandardCharsets.UTF_8));
                            fragmented = null;
                        }
                        break;
                    default:
                        break; // binary/pong — ignore
                }
            }
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static void writeFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        int len = payload.length;
        if (len < 126) {
            out.write(0x80 | opcode);
            out.write(len);
        } else if (len <= 0xFFFF) {
            out.write(0x80 | opcode);
            out.write(126);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x80 | opcode);
            out.write(127);
            for (int i = 7; i >= 0; i--)
                out.write((int) ((len >>> (8 * i)) & 0xFF));
        }
        out.write(payload);
        out.flush();
    }

    private static String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1, c;
        while ((c = in.read()) >= 0) {
            if (prev == '\r' && c == '\n') {
                byte[] bytes = buf.toByteArray();
                return new String(bytes, 0, bytes.length - 1, StandardCharsets.ISO_8859_1);
            }
            buf.write(c);
            prev = c;
        }
        return null;
    }

    private static long readN(InputStream in, int n) throws IOException {
        long v = 0;
        for (int i = 0; i < n; i++)
            v = (v << 8) | in.read();
        return v;
    }

    private static byte[] readBytes(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        return buf;
    }
}
