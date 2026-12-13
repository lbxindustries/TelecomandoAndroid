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
    /** Stato della TV: TRUE accesa, FALSE in standby, null sconosciuto. */
    private volatile Boolean tvOn;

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

    public Boolean isTvOn() {
        return tvOn;
    }

    /** MAC della TV ricavati automaticamente (per il Wake-on-LAN). */
    public List<String> knownMacs() {
        List<String> out = new ArrayList<>();
        String s = store.get("tv_macs");
        if (s != null) for (String m : s.split(",")) if (!m.isEmpty()) out.add(m);
        return out;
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
        tvOn = null;
        // descrittore UPnP: versione del protocollo e MAC della TV (per accenderla)
        String desc = VidaaAuth.fetchDescriptor(host);
        List<String> macs = VidaaAuth.parseMacs(desc);
        if (!macs.isEmpty()) {
            store.put("tv_macs", String.join(",", macs));
            log("MAC della TV rilevati: " + macs);
        }
        SSLContext tls = MiniMqtt.trustAllContext(keyManagers);
        log("Connessione a " + host + ":" + PORT
                + (keyManagers != null ? " con certificato client" : " senza certificato client"));

        // 1) token salvato da un'associazione precedente
        if (host.equals(store.get("tok_host")) && tryToken(tls)) return;

        // 2) credenziali generate, metodo scelto in base alla versione del protocollo
        int proto = VidaaAuth.parseProtocol(desc);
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
                "/remoteapp/mobile/broadcast/platform_service/actions/tvsleep",
        };
        for (String t : topics) mqtt.subscribe(t);
        cb.onStatus("Connesso a " + host, true);
        if (authenticated || method == VidaaAuth.Method.STATIC) requestState();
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

    /** Chiede alla TV se è accesa o in standby (risposta su .../state). */
    public void requestState() throws Exception {
        publish("/remoteapp/tv/ui_service/" + topicId + "/actions/gettvstate", "");
    }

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
            } else if (topic.endsWith("/tvsleep")) {
                tvOn = false;
                log("La TV è andata in standby");
            } else if (j != null && j.has("statetype")) {
                String st = j.optString("statetype");
                if ("authentication".equals(st)) {
                    if (!authenticated) cb.onPinRequested();
                } else {
                    tvOn = !st.startsWith("fake_sleep");
                    log("Stato TV: " + (tvOn ? "accesa" : "standby") + " (" + st + ")");
                }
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

    /**
     * Invia il "magic packet" a tutti i MAC indicati, su tutti gli indirizzi di broadcast
     * delle reti locali del telefono (richiede "Wake on LAN/WLAN" attivo sulla TV).
     */
    public static int wakeOnLan(List<String> macs, String host) throws Exception {
        List<InetAddress> targets = new ArrayList<>();
        targets.add(InetAddress.getByName("255.255.255.255"));
        for (java.net.NetworkInterface ni : Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp() || ni.isLoopback()) continue;
            for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                InetAddress b = ia.getBroadcast();
                if (b != null && !targets.contains(b)) targets.add(b);
            }
        }
        if (host != null && host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
            InetAddress sub = InetAddress.getByName(host.substring(0, host.lastIndexOf('.')) + ".255");
            if (!targets.contains(sub)) targets.add(sub);
            targets.add(InetAddress.getByName(host));
        }
        int sent = 0;
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            for (String mac : macs) {
                byte[] pkt = magicPacket(mac);
                for (InetAddress a : targets) {
                    for (int port : new int[]{9, 7}) {
                        for (int r = 0; r < 3; r++) {
                            try {
                                s.send(new DatagramPacket(pkt, pkt.length, a, port));
                                sent++;
                            } catch (Exception ignored) {
                                // indirizzo non raggiungibile da questa rete: proviamo gli altri
                            }
                        }
                    }
                }
            }
        }
        if (sent == 0) throw new java.io.IOException("nessun pacchetto inviato: sei collegato al Wi-Fi?");
        return sent;
    }

    static byte[] magicPacket(String mac) {
        String hex = mac.replaceAll("[^0-9A-Fa-f]", "");
        if (hex.length() != 12) throw new IllegalArgumentException("Indirizzo MAC non valido: " + mac);
        byte[] pkt = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) pkt[i] = (byte) 0xFF;
        for (int i = 6; i < pkt.length; i++) {
            int k = (i - 6) % 6;
            pkt[i] = (byte) Integer.parseInt(hex.substring(k * 2, k * 2 + 2), 16);
        }
        return pkt;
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
