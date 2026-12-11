package com.chaos.wea;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal RFC 6455 client for ws:// and wss:// (TLS with hostname verification; trust anchors
 * from the app's network security config: system + user CAs), text messages
 * (fragmented or not), ping/pong, close. Blocking; run {@link #readLoop} on its own thread.
 * No extensions or subprotocols.
 */
final class WsClient {
    interface Listener {
        void onText(String message);
    }

    static final int MAX_MESSAGE = 256 * 1024;
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SecureRandom RNG = new SecureRandom();

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private volatile long lastRxMillis;

    private WsClient(Socket s) throws IOException {
        socket = s;
        in = s.getInputStream();
        out = s.getOutputStream();
        lastRxMillis = System.currentTimeMillis();
    }

    static WsClient connect(URI uri, int timeoutMs) throws IOException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean secure = scheme.equals("wss");
        if (!secure && !scheme.equals("ws")) throw new IOException("URL must be ws:// or wss://");
        String host = uri.getHost();
        if (host == null) throw new IOException("no host in URL");
        int port = uri.getPort() > 0 ? uri.getPort() : (secure ? 443 : 80);

        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            Socket conn = s;
            if (secure) {
                // Layer TLS over the connected socket, with the host name for SNI and verification.
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(s, host, port, true);
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.setSoTimeout(timeoutMs);
                tls.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, tls.getSession())) {
                    tls.close();
                    throw new IOException("TLS hostname mismatch for " + host);
                }
                conn = tls;
            }
            WsClient c = new WsClient(conn);
            c.handshake(uri, host, port, secure ? 443 : 80);
            conn.setSoTimeout(0);   // liveness is checked by FeedMonitor's watchdog
            conn.setKeepAlive(true);
            return c;
        } catch (IOException | RuntimeException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private void handshake(URI uri, String host, int port, int defaultPort) throws IOException {
        byte[] nonce = new byte[16];
        RNG.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + (port == defaultPort ? "" : ":" + port) + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "User-Agent: ChaOS-WEA/1\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String status = readLine();
        if (status == null || !status.matches("HTTP/1\\.[01] 101.*")) {
            throw new IOException("WebSocket upgrade refused: " + status);
        }
        String accept = null;
        boolean upgrade = false;
        for (String line; (line = readLine()) != null && !line.isEmpty(); ) {
            int c = line.indexOf(':');
            if (c < 0) continue;
            String name = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(c + 1).trim();
            if (name.equals("sec-websocket-accept")) accept = value;
            if (name.equals("upgrade") && value.equalsIgnoreCase("websocket")) upgrade = true;
        }
        String expect;
        try {
            expect = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IOException(e);
        }
        if (!upgrade || !expect.equals(accept)) throw new IOException("bad WebSocket handshake");
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("header line too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("ISO-8859-1");
    }

    long lastRxMillis() {
        return lastRxMillis;
    }

    /** Blocks until the connection closes or fails. */
    void readLoop(Listener l) throws IOException {
        ByteArrayOutputStream msg = null;
        while (true) {
            int b0 = readByte();
            int b1 = readByte();
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0f;
            if ((b1 & 0x80) != 0) throw new IOException("masked frame from server");
            long len = b1 & 0x7f;
            if (len == 126) len = (readByte() << 8) | readByte();
            else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
            }
            if (len < 0 || len > MAX_MESSAGE) throw new IOException("frame too large: " + len);
            byte[] data = readFully((int) len);
            lastRxMillis = System.currentTimeMillis();

            switch (op) {
                case 0x0: // continuation
                    if (msg == null) throw new IOException("unexpected continuation");
                    msg.write(data);
                    if (msg.size() > MAX_MESSAGE) throw new IOException("message too large");
                    if (fin) {
                        l.onText(msg.toString("UTF-8"));
                        msg = null;
                    }
                    break;
                case 0x1: // text
                    if (fin) {
                        l.onText(new String(data, StandardCharsets.UTF_8));
                    } else {
                        msg = new ByteArrayOutputStream();
                        msg.write(data);
                    }
                    break;
                case 0x2: // binary: not used by the feed
                    break;
                case 0x8: // close
                    sendFrame(0x8, data.length >= 2 ? new byte[] {data[0], data[1]} : new byte[0]);
                    throw new EOFException("closed by server");
                case 0x9: // ping
                    sendFrame(0xA, data);
                    break;
                case 0xA: // pong
                    break;
                default:
                    throw new IOException("bad opcode " + op);
            }
        }
    }

    void ping() throws IOException {
        sendFrame(0x9, new byte[0]);
    }

    void close() {
        try {
            sendFrame(0x8, new byte[] {0x03, (byte) 0xe8});   // 1000 normal closure
        } catch (IOException ignored) {
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** Send one text message (used for hello / delivery acks). */
    void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Client frames are always masked (RFC 6455 5.3). */
    private synchronized void sendFrame(int opcode, byte[] payload) throws IOException {
        if (opcode >= 0x8 && payload.length > 125) throw new IOException("control payload too long");
        if (payload.length > MAX_MESSAGE) throw new IOException("message too large");
        byte[] mask = new byte[4];
        RNG.nextBytes(mask);
        int n = payload.length;
        int hdr = n < 126 ? 2 : (n < 65536 ? 4 : 10);
        byte[] f = new byte[hdr + 4 + n];
        f[0] = (byte) (0x80 | opcode);
        if (n < 126) {
            f[1] = (byte) (0x80 | n);
        } else if (n < 65536) {
            f[1] = (byte) (0x80 | 126);
            f[2] = (byte) (n >> 8);
            f[3] = (byte) n;
        } else {
            f[1] = (byte) (0x80 | 127);
            for (int i = 0; i < 8; i++) f[2 + i] = (byte) (((long) n) >>> (56 - 8 * i));
        }
        System.arraycopy(mask, 0, f, hdr, 4);
        for (int i = 0; i < n; i++) f[hdr + 4 + i] = (byte) (payload[i] ^ mask[i & 3]);
        out.write(f);
        out.flush();
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("connection closed");
        return b;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException("connection closed");
            off += r;
        }
        return b;
    }
}
