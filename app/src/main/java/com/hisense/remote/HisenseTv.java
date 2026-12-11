package com.hisense.remote;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Logica di controllo di una TV Hisense (VIDAA) via MQTT sulla porta 36669. */
public class HisenseTv implements MiniMqtt.Listener {

    public static final int PORT = 36669;
    private static final String USER = "hisenseservice";
    private static final String PASS = "multimqttservice";

    public interface Callback {
        void onStatus(String text, boolean connected);
        void onPinRequested();
        void onPaired(boolean ok);
    }

    private final String clientId;
    private final Callback cb;
    private MiniMqtt mqtt;

    public HisenseTv(String clientId, Callback cb) {
        this.clientId = clientId;
        this.cb = cb;
    }

    public boolean isConnected() {
        return mqtt != null && mqtt.isConnected();
    }

    /** Si connette provando prima TLS (modelli recenti) e poi connessione in chiaro (modelli vecchi). */
    public void connect(String host) throws Exception {
        disconnect();
        Exception last = null;
        for (boolean tls : new boolean[]{true, false}) {
            MiniMqtt m = new MiniMqtt(this);
            try {
                m.connect(host, PORT, tls, clientId, USER, PASS);
                mqtt = m;
                String base = "/remoteapp/mobile/" + clientId + "/";
                m.subscribe(base + "#");
                m.subscribe("/remoteapp/mobile/broadcast/#");
                cb.onStatus("Connesso a " + host + (tls ? " (TLS)" : ""), true);
                return;
            } catch (Exception e) {
                last = e;
                m.disconnect();
            }
        }
        throw last;
    }

    public void disconnect() {
        if (mqtt != null) mqtt.disconnect();
        mqtt = null;
    }

    public void sendKey(String key) throws Exception {
        requireConnected();
        mqtt.publish("/remoteapp/tv/remote_service/" + clientId + "$normal/actions/sendkey", key);
    }

    public void launchApp(String name, String url) throws Exception {
        requireConnected();
        String json = "{\"appId\":\"\",\"name\":\"" + name + "\",\"url\":\"" + url
                + "\",\"urlType\":37,\"storeType\":0}";
        mqtt.publish("/remoteapp/tv/ui_service/" + clientId + "/actions/launchapp", json);
    }

    /** Avvia l'associazione: la TV mostra un codice PIN a 4 cifre. */
    public void startPairing() throws Exception {
        requireConnected();
        mqtt.publish("/remoteapp/tv/ui_service/" + clientId + "/actions/vidaa_app_connect",
                "{\"app_version\":2,\"connect_result\":0,\"device_type\":\"Mobile App\"}");
    }

    public void sendPin(String pin) throws Exception {
        requireConnected();
        mqtt.publish("/remoteapp/tv/ui_service/" + clientId + "/actions/authenticationcode",
                "{\"authNum\":" + pin.replaceAll("[^0-9]", "") + "}");
    }

    private void requireConnected() throws Exception {
        if (!isConnected()) throw new IllegalStateException("TV non connessa");
    }

    @Override
    public void onMessage(String topic, String payload) {
        if (topic.endsWith("/ui_service/data/authentication")) {
            // la TV chiede il codice mostrato a schermo
            if (!payload.contains("\"result\":1")) cb.onPinRequested();
        } else if (topic.endsWith("/ui_service/data/authenticationcode")) {
            cb.onPaired(payload.contains("\"result\":1"));
        }
    }

    @Override
    public void onDisconnected(Exception cause) {
        cb.onStatus("Disconnesso", false);
    }

    // ---------------------------------------------------------------- Wake on LAN

    /** Invia il "magic packet" per accendere la TV (richiede "Wake on LAN/WLAN" attivo sulla TV). */
    public static void wakeOnLan(String mac, String host) throws Exception {
        String hex = mac.replaceAll("[^0-9A-Fa-f]", "");
        if (hex.length() != 12) throw new IllegalArgumentException("Indirizzo MAC non valido");
        byte[] macBytes = new byte[6];
        for (int i = 0; i < 6; i++)
            macBytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        byte[] pkt = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) pkt[i] = (byte) 0xFF;
        for (int i = 6; i < pkt.length; i += 6) System.arraycopy(macBytes, 0, pkt, i, 6);

        List<String> targets = new ArrayList<>();
        targets.add("255.255.255.255");
        if (host != null && host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
            targets.add(host.substring(0, host.lastIndexOf('.')) + ".255");
            targets.add(host);
        }
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            for (String t : targets) {
                InetAddress a = InetAddress.getByName(t);
                for (int port : new int[]{7, 9}) {
                    for (int r = 0; r < 3; r++) s.send(new DatagramPacket(pkt, pkt.length, a, port));
                }
            }
        }
    }

    // ---------------------------------------------------------------- Ricerca TV

    /** Cerca nella sottorete /24 dispositivi con la porta 36669 aperta. */
    public static List<String> scan(String localIp) throws InterruptedException {
        String prefix = localIp.substring(0, localIp.lastIndexOf('.') + 1);
        List<String> found = Collections.synchronizedList(new ArrayList<>());
        ExecutorService ex = Executors.newFixedThreadPool(48);
        for (int i = 1; i < 255; i++) {
            final String ip = prefix + i;
            if (ip.equals(localIp)) continue;
            ex.execute(() -> {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(ip, PORT), 400);
                    found.add(ip);
                } catch (Exception ignored) {}
            });
        }
        ex.shutdown();
        ex.awaitTermination(30, TimeUnit.SECONDS);
        return found;
    }
}
