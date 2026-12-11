package com.hisense.remote;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Client MQTT 3.1.1 minimale (QoS 0) sufficiente per parlare con le TV Hisense VIDAA.
 * Le TV usano un certificato autofirmato, quindi il certificato del server non viene verificato
 * (la connessione resta comunque nella rete locale).
 */
public class MiniMqtt {

    public interface Listener {
        void onMessage(String topic, String payload);
        void onDisconnected(Exception cause);
    }

    private Socket socket;
    private OutputStream out;
    private DataInputStream in;
    private Thread reader;
    private Thread pinger;
    private volatile boolean running;
    private int packetId = 1;
    private final Listener listener;

    public MiniMqtt(Listener listener) {
        this.listener = listener;
    }

    /** La TV ha rifiutato la connessione con un codice CONNACK. */
    public static class RefusedException extends IOException {
        public final int code;
        RefusedException(int code) {
            super("connessione rifiutata dalla TV (codice " + code + ")");
            this.code = code;
        }
    }

    /** Contesto TLS che non verifica il certificato della TV (autofirmato). */
    public static SSLContext trustAllContext(javax.net.ssl.KeyManager[] keyManagers) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(keyManagers, new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, null);
        return ctx;
    }

    /** @param tls contesto TLS, oppure null per una connessione in chiaro */
    public synchronized void connect(String host, int port, SSLContext tls, String clientId,
                                     String user, String pass) throws Exception {
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 4000);
        raw.setSoTimeout(6000);
        raw.setTcpNoDelay(true);
        Socket s = raw;
        if (tls != null) {
            SSLSocket ssl = (SSLSocket) tls.getSocketFactory().createSocket(raw, host, port, true);
            ssl.startHandshake();
            s = ssl;
        }
        socket = s;
        out = s.getOutputStream();
        in = new DataInputStream(s.getInputStream());

        // CONNECT
        ByteArrayOutputStream vh = new ByteArrayOutputStream();
        writeString(vh, "MQTT");
        vh.write(4);                 // protocol level 3.1.1
        int flags = 0x02;            // clean session
        if (user != null) flags |= 0x80;
        if (pass != null) flags |= 0x40;
        vh.write(flags);
        vh.write(0); vh.write(30);   // keep alive 30 s
        writeString(vh, clientId);
        if (user != null) writeString(vh, user);
        if (pass != null) writeString(vh, pass);
        sendPacket(0x10, vh.toByteArray());

        // CONNACK
        int type = in.readUnsignedByte();
        int len = readRemainingLength();
        byte[] body = new byte[len];
        in.readFully(body);
        if ((type & 0xF0) != 0x20 || len < 2) {
            closeQuietly();
            throw new IOException("risposta MQTT non valida");
        }
        if (body[1] != 0) {
            closeQuietly();
            throw new RefusedException(body[1]);
        }

        socket.setSoTimeout(0);
        running = true;
        reader = new Thread(this::readLoop, "mqtt-reader");
        reader.start();
        pinger = new Thread(this::pingLoop, "mqtt-ping");
        pinger.start();
    }

    public boolean isConnected() {
        return running && socket != null && !socket.isClosed();
    }

    public void publish(String topic, String payload) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeString(b, topic);
        byte[] p = payload.getBytes(StandardCharsets.UTF_8);
        b.write(p, 0, p.length);
        sendPacket(0x30, b.toByteArray());
    }

    public void subscribe(String topic) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int id;
        synchronized (this) { id = packetId++; if (packetId > 0xFFFF) packetId = 1; }
        b.write(id >> 8); b.write(id & 0xFF);
        writeString(b, topic);
        b.write(0);
        sendPacket(0x82, b.toByteArray());
    }

    public void disconnect() {
        running = false;
        try { if (out != null) sendPacket(0xE0, new byte[0]); } catch (Exception ignored) {}
        closeQuietly();
    }

    private void closeQuietly() {
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        if (pinger != null) pinger.interrupt();
    }

    private void pingLoop() {
        while (running) {
            try {
                Thread.sleep(20000);
                sendPacket(0xC0, new byte[0]);
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                fail(e);
                return;
            }
        }
    }

    private void readLoop() {
        try {
            while (running) {
                int type = in.readUnsignedByte();
                int len = readRemainingLength();
                byte[] body = new byte[len];
                in.readFully(body);
                if ((type & 0xF0) == 0x30) {
                    int tlen = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                    String topic = new String(body, 2, tlen, StandardCharsets.UTF_8);
                    int pos = 2 + tlen;
                    int qos = (type >> 1) & 0x03;
                    if (qos > 0) pos += 2;
                    String payload = new String(body, pos, len - pos, StandardCharsets.UTF_8);
                    listener.onMessage(topic, payload);
                }
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    private void fail(Exception e) {
        if (!running) return;
        running = false;
        closeQuietly();
        listener.onDisconnected(e);
    }

    private synchronized void sendPacket(int header, byte[] body) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(header);
        int len = body.length;
        do {
            int digit = len % 128;
            len /= 128;
            if (len > 0) digit |= 0x80;
            b.write(digit);
        } while (len > 0);
        b.write(body, 0, body.length);
        out.write(b.toByteArray());
        out.flush();
    }

    private int readRemainingLength() throws IOException {
        int mult = 1, value = 0, d;
        do {
            d = in.readUnsignedByte();
            value += (d & 127) * mult;
            mult *= 128;
        } while ((d & 128) != 0);
        return value;
    }

    private static void writeString(ByteArrayOutputStream b, String s) {
        byte[] d = s.getBytes(StandardCharsets.UTF_8);
        b.write(d.length >> 8);
        b.write(d.length & 0xFF);
        b.write(d, 0, d.length);
    }
}
