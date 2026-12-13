package com.hisense.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Arrays;
import java.util.Collections;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements HisenseTv.Callback {

    /** Tasti che si ripetono tenendoli premuti. */
    private static final Set<String> REPEAT_KEYS = new HashSet<>(Arrays.asList(
            "KEY_VOLUMEUP", "KEY_VOLUMEDOWN", "KEY_CHANNELUP", "KEY_CHANNELDOWN",
            "KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT"));

    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private HisenseTv tv;
    private TextView status;
    private View dot;
    private volatile boolean connecting;
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private static final int REQ_CERT = 1, REQ_KEY = 2;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("remote", MODE_PRIVATE);

        String clientId = prefs.getString("clientId", null);
        if (clientId == null) {
            // ID in formato MAC, come quello usato dall'app ufficiale
            Random r = new Random();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format(Locale.US, "%02X", i == 0 ? (r.nextInt(256) & 0xFE) | 0x02 : r.nextInt(256)));
            }
            clientId = sb.toString();
            prefs.edit().putString("clientId", clientId).apply();
        }
        HisenseTv.Store store = new HisenseTv.Store() {
            public String get(String k) { return prefs.getString(k, null); }
            public void put(String k, String v) { prefs.edit().putString(k, v).apply(); }
        };
        tv = new HisenseTv(clientId.toLowerCase(Locale.US), store, this);
        loadCertificate();

        status = findViewById(R.id.status);
        dot = findViewById(R.id.dot);
        findViewById(R.id.btnSettings).setOnClickListener(v -> showSettings());
        View numpad = findViewById(R.id.numpad);
        findViewById(R.id.btnNumpad).setOnClickListener(v ->
                numpad.setVisibility(numpad.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        bindKeys(findViewById(R.id.root));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (getIp().isEmpty()) {
            showSettings();
        } else {
            connectAsync();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        net.execute(tv::disconnect);
    }

    // ------------------------------------------------------------------ Tasti

    private void bindKeys(View v) {
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) bindKeys(g.getChildAt(i));
            return;
        }
        Object tag = v.getTag();
        if (!(tag instanceof String)) return;
        String t = (String) tag;
        if (t.startsWith("APP:")) {
            String[] p = t.split(":");
            v.setOnClickListener(b -> {
                haptic(b);
                run(() -> tv.launchApp(p[1], p[2]));
            });
        } else if (t.equals("KEY_POWER")) {
            v.setOnClickListener(b -> {
                haptic(b);
                powerPressed();
            });
        } else if (REPEAT_KEYS.contains(t)) {
            setupRepeat(v, t);
        } else if (t.startsWith("KEY_")) {
            v.setOnClickListener(b -> {
                haptic(b);
                send(t);
            });
        }
    }

    private void setupRepeat(View v, String key) {
        final Runnable[] repeater = new Runnable[1];
        repeater[0] = () -> {
            send(key);
            ui.postDelayed(repeater[0], 150);
        };
        v.setOnTouchListener((b, e) -> {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    b.setPressed(true);
                    haptic(b);
                    send(key);
                    ui.postDelayed(repeater[0], 450);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    b.setPressed(false);
                    ui.removeCallbacks(repeater[0]);
                    return true;
            }
            return false;
        });
    }

    /** Usa anche i tasti volume fisici del telefono. */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (tv.isConnected()) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) { send("KEY_VOLUMEUP"); return true; }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { send("KEY_VOLUMEDOWN"); return true; }
        }
        return super.onKeyDown(keyCode, event);
    }

    private volatile boolean poweringOn;

    /** MAC per il Wake-on-LAN: quello scritto nelle impostazioni più quelli rilevati dalla TV. */
    private List<String> wolMacs() {
        List<String> macs = new java.util.ArrayList<>();
        String manual = prefs.getString("mac", "").trim();
        if (!manual.isEmpty()) macs.add(manual);
        for (String m : tv.knownMacs()) if (!macs.contains(m)) macs.add(m);
        return macs;
    }

    private void wake(List<String> macs) {
        if (macs.isEmpty()) return;
        try {
            int n = HisenseTv.wakeOnLan(macs, getIp());
            onLog("Wake-on-LAN inviato a " + macs + " (" + n + " pacchetti)");
        } catch (Exception e) {
            onLog("Wake-on-LAN fallito: " + e);
        }
    }

    private void powerPressed() {
        if (poweringOn) {
            toast("Accensione in corso…");
            return;
        }
        net.execute(() -> {
            List<String> macs = wolMacs();
            if (tv.isConnected()) {
                Boolean on = tv.isTvOn();
                onLog("Tasto accensione: TV " + (on == null ? "stato sconosciuto" : on ? "accesa" : "in standby"));
                try {
                    tv.sendKey("KEY_POWER");
                } catch (Exception e) {
                    onLog("KEY_POWER non inviato: " + e);
                }
                // in standby (o se non sappiamo) mandiamo anche il Wake-on-LAN: su una TV accesa non fa nulla
                if (!Boolean.TRUE.equals(on)) wake(macs);
                return;
            }
            // TV non raggiungibile: è spenta del tutto
            if (macs.isEmpty()) {
                toast("Non conosco il MAC della TV. Accendila una volta col telecomando: "
                        + "l'app lo rileverà da sola. Oppure scrivilo in ⚙");
                return;
            }
            new Thread(this::powerOnLoop, "power-on").start();
        });
    }

    /** Accende la TV spenta: Wake-on-LAN ripetuto finché la TV risponde, poi KEY_POWER se resta in standby. */
    private void powerOnLoop() {
        poweringOn = true;
        connecting = true;
        onStatus("Accensione della TV…", false);
        toast("Accensione della TV…");
        try {
            for (int attempt = 0; attempt < 15; attempt++) {
                wake(wolMacs());
                try {
                    Thread.sleep(3000);
                    tv.connect(getIp());
                } catch (Exception e) {
                    continue;   // la TV non risponde ancora
                }
                // connessi: chiediamo lo stato e, se è ancora in standby, premiamo "power"
                for (int i = 0; i < 10 && tv.isTvOn() == null; i++) Thread.sleep(300);
                if (Boolean.FALSE.equals(tv.isTvOn())) {
                    onLog("TV raggiunta ma in standby: invio KEY_POWER");
                    tv.sendKey("KEY_POWER");
                }
                toast("TV raggiunta ✔");
                return;
            }
            onStatus("La TV non si è accesa", false);
            toast("La TV non risponde. Controlla che sulla TV sia attivo \"Wake on LAN\" / \"Wake on Wireless LAN\"");
        } catch (Exception e) {
            onLog("Accensione: " + e);
        } finally {
            connecting = false;
            poweringOn = false;
        }
    }

    private void haptic(View v) {
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    private void send(String key) {
        if (!tv.isConnected()) {
            connectAsync();
            return;
        }
        run(() -> tv.sendKey(key));
    }

    private interface NetTask { void go() throws Exception; }

    private void run(NetTask task) {
        net.execute(() -> {
            try {
                task.go();
            } catch (Exception e) {
                toast("Errore: " + e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------- Connessione

    private String getIp() {
        return prefs.getString("ip", "");
    }

    private void connectAsync() {
        String ip = getIp();
        if (ip.isEmpty() || connecting || tv.isConnected()) return;
        connecting = true;
        onStatus("Connessione a " + ip + "…", false);
        net.execute(() -> {
            try {
                tv.connect(ip);
            } catch (Exception e) {
                onLog("Connessione fallita: " + e);
                if (!(e instanceof MiniMqtt.RefusedException)) {
                    onStatus("TV non raggiungibile (" + ip + ") — vedi Diagnostica", false);
                }
            } finally {
                connecting = false;
            }
        });
    }

    @Override
    public void onStatus(String text, boolean connected) {
        ui.post(() -> {
            status.setText(text);
            dot.setBackgroundResource(connected ? R.drawable.key_ok : R.drawable.key_power);
        });
    }

    @Override
    public void onPinRequested() {
        ui.post(this::askPin);
    }

    @Override
    public void onPaired(boolean ok) {
        toast(ok ? "Associazione completata ✔" : "Codice errato, riprova");
    }

    @Override
    public void onLog(String line) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
        synchronized (logLines) {
            logLines.addLast(t + "  " + line);
            while (logLines.size() > 300) logLines.removeFirst();
        }
    }

    private void showLog() {
        StringBuilder sb = new StringBuilder();
        sb.append("App 1.2 · Android ").append(android.os.Build.VERSION.RELEASE)
                .append(" · IP TV ").append(getIp()).append("\n\n");
        synchronized (logLines) {
            for (String l : logLines) sb.append(l).append("\n");
        }
        String text = sb.toString();
        TextView tvLog = new TextView(this);
        tvLog.setText(text);
        tvLog.setTextIsSelectable(true);
        tvLog.setTextSize(11);
        tvLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tvLog.setPadding(pad, pad, pad, pad);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tvLog);
        new AlertDialog.Builder(this)
                .setTitle("Diagnostica")
                .setView(sv)
                .setPositiveButton("Copia", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("diagnostica", text));
                    toast("Copiato negli appunti");
                })
                .setNegativeButton("Chiudi", null)
                .show();
    }

    // ------------------------------------------------------ Certificato client

    private void loadCertificate() {
        String cert = prefs.getString("cert_pem", null);
        String key = prefs.getString("key_pem", null);
        if (cert == null || key == null) {
            tv.setClientCertificate(null);
            return;
        }
        try {
            tv.setClientCertificate(VidaaAuth.keyManagers(cert, key));
            onLog("Certificato client caricato");
        } catch (Exception e) {
            tv.setClientCertificate(null);
            onLog("Certificato client non valido: " + e);
            toast("Certificato non valido: " + e.getMessage());
        }
    }

    private void pickFile(int req) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, req);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        String text = readText(data.getData());
        if (text == null || !text.contains("-----BEGIN")) {
            toast("Il file non è in formato PEM");
            return;
        }
        if (req == REQ_CERT) {
            prefs.edit().putString("cert_pem", text).apply();
            toast("Certificato importato. Ora scegli la chiave privata (.key)");
            pickFile(REQ_KEY);
        } else if (req == REQ_KEY) {
            prefs.edit().putString("key_pem", text).apply();
            loadCertificate();
            reconnect();
        }
    }

    private String readText(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private void reconnect() {
        net.execute(tv::disconnect);
        ui.postDelayed(this::connectAsync, 300);
    }

    // ------------------------------------------------------------ Impostazioni

    private void showSettings() {
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView l1 = new TextView(this);
        l1.setText("Indirizzo IP della TV");
        EditText ip = new EditText(this);
        ip.setHint("es. 192.168.1.50");
        ip.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ip.setText(getIp());

        Button scan = new Button(this);
        scan.setText("🔍 Cerca TV nella rete Wi-Fi");
        scan.setOnClickListener(v -> scanNetwork(ip, scan));

        TextView l2 = new TextView(this);
        l2.setText("\nMAC della TV (facoltativo: viene rilevato da solo)");
        EditText mac = new EditText(this);
        List<String> detected = tv.knownMacs();
        mac.setHint(detected.isEmpty() ? "es. AA:BB:CC:DD:EE:FF"
                : "rilevato: " + String.join(", ", detected));
        mac.setText(prefs.getString("mac", ""));

        Button pair = new Button(this);
        pair.setText("🔑 Associa telefono (codice PIN)");
        pair.setOnClickListener(v -> {
            save(ip, mac);
            net.execute(() -> {
                try {
                    tv.clearToken();
                    if (tv.isConnected()) tv.disconnect();
                    tv.connect(getIp());   // senza token avvia da sola l'associazione
                    if (tv.usesStaticLogin()) tv.startPairing();
                    ui.post(this::askPin);
                } catch (Exception e) {
                    toast("Impossibile contattare la TV: " + e.getMessage());
                }
            });
        });

        Button cert = new Button(this);
        cert.setText(prefs.getString("cert_pem", null) != null
                ? "📄 Certificato client: importato (cambia)" : "📄 Importa certificato client (facoltativo)");
        cert.setOnClickListener(v -> pickFile(REQ_CERT));

        Button forget = new Button(this);
        forget.setText("♻ Dimentica associazione");
        forget.setOnClickListener(v -> {
            tv.clearToken();
            toast("Associazione rimossa: alla prossima connessione la TV chiederà un nuovo PIN");
            reconnect();
        });

        Button diag = new Button(this);
        diag.setText("🩺 Diagnostica");
        diag.setOnClickListener(v -> showLog());

        TextView help = new TextView(this);
        help.setText("\nIl telefono e la TV devono essere sulla stessa rete Wi-Fi. "
                + "Trovi IP e MAC sulla TV in Impostazioni › Rete › Informazioni di rete.");
        help.setTextSize(12);

        box.addView(l1); box.addView(ip); box.addView(scan);
        box.addView(l2); box.addView(mac); box.addView(pair);
        box.addView(cert); box.addView(diag); box.addView(forget); box.addView(help);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("Impostazioni TV")
                .setView(scroll)
                .setPositiveButton("Salva", (d, w) -> {
                    save(ip, mac);
                    reconnect();
                })
                .setNegativeButton("Annulla", null)
                .show();
    }

    private void save(EditText ip, EditText mac) {
        prefs.edit()
                .putString("ip", ip.getText().toString().trim())
                .putString("mac", mac.getText().toString().trim())
                .apply();
    }

    private AlertDialog pinDialog;

    private void askPin() {
        if (pinDialog != null && pinDialog.isShowing()) return;
        EditText pin = new EditText(this);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER);
        pin.setHint("Codice mostrato sulla TV");
        pinDialog = new AlertDialog.Builder(this)
                .setTitle("Inserisci il PIN")
                .setMessage("Scrivi il codice a 4 cifre che appare sullo schermo della TV.")
                .setView(pin)
                .setPositiveButton("OK", (d, w) -> run(() -> tv.sendPin(pin.getText().toString())))
                .setNegativeButton("Annulla", null)
                .show();
    }

    private void scanNetwork(EditText target, Button btn) {
        String local = localIp();
        if (local == null) {
            toast("Collegati al Wi-Fi di casa");
            return;
        }
        btn.setEnabled(false);
        btn.setText("Ricerca in corso…");
        new Thread(() -> {
            List<String> found;
            try {
                found = HisenseTv.scan(local);
            } catch (InterruptedException e) {
                found = Collections.emptyList();
            }
            List<String> res = found;
            ui.post(() -> {
                btn.setEnabled(true);
                btn.setText("🔍 Cerca TV nella rete Wi-Fi");
                if (res.isEmpty()) {
                    toast("Nessuna TV trovata. Verifica che sia accesa.");
                } else if (res.size() == 1) {
                    target.setText(res.get(0));
                    toast("TV trovata: " + res.get(0));
                } else {
                    String[] items = res.toArray(new String[0]);
                    new AlertDialog.Builder(this).setTitle("TV trovate")
                            .setItems(items, (d, i) -> target.setText(items[i])).show();
                }
            });
        }).start();
    }

    private static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void toast(String msg) {
        ui.post(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }
}
