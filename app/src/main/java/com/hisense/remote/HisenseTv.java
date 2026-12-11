package com.hisense.remote;

import org.json.JSONObject;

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

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;

/**
 * Controllo di una TV Hisense VIDAA via MQTT (porta 36669).
 *
 * Gestisce sia i firmware vecchi (credenziali fisse) sia quelli recenti
 * (credenziali dinamiche + PIN + token).
 */
public class HisenseTv implements MiniMqtt.Listener {

    public static final int PORT = 36669;

    /** Memoria persistente chiave/valore (SharedPreferences nell'app). */
    public interface Store {
        String get(String key);
        void put(String key, String value);
    }

    public interface Callback {
        void onStatus(String text, boolean connected);
        void onPinRequested();
        void onPaired(boolean ok);
        void onLog(String line);
    }

    private final Store store;
    private final Callback cb;
    private final String uuid;          // identificativo del telefono, formato MAC
    private KeyManager[] keyManagers;   // certificato client (facoltativo)

    private MiniMqtt mqtt;
    private String host;
    private String topicId;             // client id usato nei topic
    private String username;            // per salvare il token
    private VidaaAuth.Method method;
    private volatile boolean authenticated;

    public HisenseTv(String uuid, Store store, Callback cb) {
        this.uuid = uuid;
        this.store = store;
        this.cb = cb;
    }

    public void setClientCertificate(KeyManager[] km) {
        this.keyManagers = km;
    }

    public boolean isConnected() {
        return mqtt != null && mqtt.isConnected();
    }

    public boolean usesStaticLogin() {
        return method == VidaaAuth.Method.STATIC;
    }

    public boolean isAuthenticated() {
        return authenticated;
    }

    private void log(String s) {
        cb.onLog(s);
    }

    // ------------------------------------------------------------- Connessione

    public synchronized void connect(String host) throws Exception {
        disconnect();
        this.host = host;
        authenticated = false;
        SSLContext tls = MiniMqtt.trustAllContext(keyManagers);
        log("Connessione a " + host + ":" + PORT
                + (keyManagers != null ? " con certificato client" : " senza certificato client"));

        // 1) token salvato da un'associazione precedente
        if (host.equals(store.get("tok_host")) && tryToken(tls)) return;

        // 2) credenziali generate, metodo scelto in base alla versione del protocollo
        int proto = VidaaAuth.detectProtocol(host);
        log("Versione protocollo TV: " + (proto < 0 ? "non rilevata" : proto));
        List<VidaaAuth.Method> order = new ArrayList<>();
        if (proto >= 3290) order.add(VidaaAuth.Method.MODERN);
        else if (proto >= 3000) order.add(VidaaAuth.Method.MIDDLE);
        else if (proto > 0) { order.add(VidaaAuth.Method.STATIC); order.add(VidaaAuth.Method.LEGACY); }
        for (VidaaAuth.Method m : VidaaAuth.Method.values()) if (!order.contains(m)) order.add(m);

        Exception last = null;
        for (VidaaAuth.Method m : order) {
            VidaaAuth.Creds c = VidaaAuth.generate(m, uuid, staticClientId(),
                    System.currentTimeMillis() / 1000);
            try {
                open(tls, c.clientId, c.username, c.password);
                method = m;
                username = c.username;
                topicId = c.clientId;
                log("Connesso con metodo " + m);
                afterConnect();
                if (m != VidaaAuth.Method.STATIC) {
                    // firmware recente: serve l'associazione con PIN per ottenere il token
                    log("Richiesta di associazione inviata: la TV dovrebbe mostrare un PIN");
                    startPairing();
                }
                return;
            } catch (MiniMqtt.RefusedException e) {
                log("Metodo " + m + ": " + e.getMessage());
                last = e;
            } catch (Exception e) {
                log("Metodo " + m + ": errore di rete/TLS: " + e);
                last = e;
                if (m == order.get(0) && !(e instanceof MiniMqtt.RefusedException)) {
                    // problema di trasporto: proviamo in chiaro (modelli molto vecchi)
                    try {
                        VidaaAuth.Creds s = VidaaAuth.generate(VidaaAuth.Method.STATIC, uuid,
                                staticClientId(), 0);
                        openPlain(s);
                        return;
                    } catch (Exception e2) {
                        log("Connessione in chiaro: " + e2);
                    }
                    if (keyManagers == null) {
                        log("La TV potrebbe richiedere il certificato client dell'app ufficiale VIDAA");
                    }
                    break;
                }
            }
        }
        cb.onStatus("Connessione rifiutata — vedi Diagnostica", false);
        throw last != null ? last : new Exception("connessione fallita");
    }

    private void openPlain(VidaaAuth.Creds s) throws Exception {
        open(null, s.clientId, s.username, s.password);
        method = VidaaAuth.Method.STATIC;
        username = s.username;
        topicId = s.clientId;
        log("Connesso in chiaro con metodo STATIC");
        afterConnect();
    }

    private boolean tryToken(SSLContext tls) {
        long now = System.currentTimeMillis();
        String cid = store.get("tok_client");
        String user = store.get("tok_user");
        String access = store.get("tok_access");
        String refresh = store.get("tok_refresh");
        long accessExp = parseLong(store.get("tok_access_exp"));
        long refreshExp = parseLong(store.get("tok_refresh_exp"));
        if (cid == null || user == null) return false;
        try {
            if (access != null && now < accessExp) {
                open(tls, cid, user, access);
                topicId = cid;
                username = user;
                method = VidaaAuth.Method.MODERN;
                authenticated = true;
                log("Connesso con il token salvato");
                afterConnect();
                return true;
            }
            if (refresh != null && now < refreshExp) {
                open(tls, cid, user, refresh);
                topicId = cid;
                username = user;
                method = VidaaAuth.Method.MODERN;
                authenticated = true;
                log("Connesso con il refresh token, rinnovo il token");
                afterConnect();
                publish("/remoteapp/tv/platform_service/" + topicId + "/data/gettoken",
                        "{\"refreshtoken\":\"" + refresh + "\"}");
                return true;
            }
            log("Token salvato scaduto: serve una nuova associazione");
        } catch (Exception e) {
            log("Token salvato non accettato: " + e.getMessage());
        }
        clearToken();
        return false;
    }

    private void open(SSLContext tls, String cid, String user, String pass) throws Exception {
        MiniMqtt m = new MiniMqtt(this);
        try {
            m.connect(host, PORT, tls, cid, user, pass);
        } catch (Exception e) {
            m.disconnect();
            throw e;
        }
        mqtt = m;
    }

    private void afterConnect() throws Exception {
        String me = "/remoteapp/mobile/" + topicId;
        String[] topics = {
                me + "/ui_service/data/authentication",
                me + "/ui_service/data/authenticationcode",
                me + "/ui_service/data/vidaa_app_connect",
                me + "/platform_service/data/tokenissuance",
                me + "/ui_service/data/state",
                "/remoteapp/mobile/broadcast/ui_service/state",
        };
        for (String t : topics) mqtt.subscribe(t);
        cb.onStatus("Connesso a " + host, true);
    }

    public void disconnect() {
        if (mqtt != null) mqtt.disconnect();
        mqtt = null;
    }

    private void publish(String topic, String payload) throws Exception {
        if (!isConnected()) throw new IllegalStateException("TV non connessa");
        log("→ " + topic + "  " + payload);
        mqtt.publish(topic, payload);
    }

    // ---------------------------------------------------------------- Comandi

    public void sendKey(String key) throws Exception {
        publish("/remoteapp/tv/remote_service/" + topicId + "/actions/sendkey", key);
    }

    public void launchApp(String name, String url) throws Exception {
        String appId = url.equals("netflix") ? "1" : url.equals("amazon") ? "2" : "3";
        publish("/remoteapp/tv/ui_service/" + topicId + "/actions/launchapp",
                "{\"appId\":\"" + appId + "\",\"name\":\"" + name + "\",\"url\":\"" + url + "\"}");
    }

    /** Avvia l'associazione: la TV mostra un codice PIN a 4 cifre. */
    public void startPairing() throws Exception {
        if (method == VidaaAuth.Method.STATIC) {
            // i firmware vecchi mostrano il PIN al primo comando di un client non autorizzato
            publish("/remoteapp/tv/ui_service/" + topicId + "/actions/gettvstate", "");
        } else {
            publish("/remoteapp/tv/ui_service/" + topicId + "/actions/vidaa_app_connect",
                    "{\"app_version\":2,\"connect_result\":0,\"device_type\":\"Mobile App\"}");
        }
    }

    public void sendPin(String pin) throws Exception {
        String digits = pin.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) throw new IllegalArgumentException("PIN vuoto");
        publish("/remoteapp/tv/ui_service/" + topicId + "/actions/authenticationcode",
                "{\"authNum\":" + Integer.parseInt(digits) + "}");
    }

    public void clearToken() {
        for (String k : new String[]{"tok_host", "tok_client", "tok_user", "tok_access",
                "tok_refresh", "tok_access_exp", "tok_refresh_exp"}) store.put(k, null);
    }

    // ------------------------------------------------------- Messaggi dalla TV

    @Override
    public void onMessage(String topic, String payload) {
        log("← " + topic + "  " + abbreviate(payload));
        JSONObject j = null;
        try {
            j = new JSONObject(payload);
        } catch (Exception ignored) {
        }
        try {
            if (topic.endsWith("/ui_service/data/authentication")) {
                if (j == null || j.optInt("result", 0) != 1) cb.onPinRequested();
            } else if (topic.endsWith("/ui_service/data/authenticationcode")) {
                boolean ok = j != null && j.optInt("result", 0) == 1;
                if (ok) {
                    authenticated = true;
                    if (method != VidaaAuth.Method.STATIC) {
                        publish("/remoteapp/tv/platform_service/" + topicId + "/data/gettoken",
                                "{\"refreshtoken\":\"\"}");
                    }
                    publish("/remoteapp/tv/ui_service/" + topicId + "/actions/authenticationcodeclose", "");
                }
                cb.onPaired(ok);
            } else if (topic.endsWith("/platform_service/data/tokenissuance") && j != null) {
                saveToken(j);
            } else if (j != null && "authentication".equals(j.optString("statetype"))
                    && !authenticated) {
                cb.onPinRequested();
            }
        } catch (Exception e) {
            log("Errore gestione messaggio: " + e);
        }
    }

    private void saveToken(JSONObject j) {
        String access = j.optString("accesstoken", "");
        if (access.isEmpty()) return;
        long now = System.currentTimeMillis();
        long day = 24L * 3600 * 1000;
        store.put("tok_host", host);
        store.put("tok_client", topicId);
        store.put("tok_user", username);
        store.put("tok_access", access);
        store.put("tok_refresh", j.optString("refreshtoken", ""));
        store.put("tok_access_exp", Long.toString(now + j.optInt("accesstoken_duration_day", 7) * day));
        store.put("tok_refresh_exp", Long.toString(now + j.optInt("refreshtoken_duration_day", 30) * day));
        authenticated = true;
        log("Token ricevuto e salvato");
    }

    @Override
    public void onDisconnected(Exception cause) {
        log("Disconnesso: " + cause);
        cb.onStatus("Disconnesso", false);
    }

    private String staticClientId() {
        return "telecomando_" + uuid.replace(":", "").toLowerCase();
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0; }
    }

    private static String abbreviate(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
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
