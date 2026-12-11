package com.hisense.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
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

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Arrays;
import java.util.Collections;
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
    private boolean connecting;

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
        tv = new HisenseTv(clientId, this);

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

    private void powerPressed() {
        String mac = prefs.getString("mac", "");
        if (tv.isConnected()) {
            send("KEY_POWER");
        } else if (!mac.isEmpty()) {
            // TV spenta: proviamo ad accenderla con Wake-on-LAN, poi a riconnetterci
            net.execute(() -> {
                try {
                    HisenseTv.wakeOnLan(mac, getIp());
                    toast("Segnale di accensione inviato");
                } catch (Exception e) {
                    toast("Accensione fallita: " + e.getMessage());
                }
            });
            ui.postDelayed(this::connectAsync, 8000);
        } else {
            toast("TV non raggiungibile. Per accenderla imposta il MAC della TV nelle impostazioni ⚙");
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
                onStatus("TV non raggiungibile (" + ip + ")", false);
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
        l2.setText("\nMAC della TV (facoltativo, per accenderla)");
        EditText mac = new EditText(this);
        mac.setHint("es. AA:BB:CC:DD:EE:FF");
        mac.setText(prefs.getString("mac", ""));

        Button pair = new Button(this);
        pair.setText("🔑 Associa telefono (codice PIN)");
        pair.setOnClickListener(v -> {
            save(ip, mac);
            net.execute(() -> {
                try {
                    if (!tv.isConnected()) tv.connect(getIp());
                    tv.startPairing();
                    ui.post(this::askPin);
                } catch (Exception e) {
                    toast("Impossibile contattare la TV: " + e.getMessage());
                }
            });
        });

        TextView help = new TextView(this);
        help.setText("\nIl telefono e la TV devono essere sulla stessa rete Wi-Fi. "
                + "Trovi IP e MAC sulla TV in Impostazioni › Rete › Informazioni di rete.");
        help.setTextSize(12);

        box.addView(l1); box.addView(ip); box.addView(scan);
        box.addView(l2); box.addView(mac); box.addView(pair); box.addView(help);

        new AlertDialog.Builder(this)
                .setTitle("Impostazioni TV")
                .setView(box)
                .setPositiveButton("Salva", (d, w) -> {
                    save(ip, mac);
                    net.execute(tv::disconnect);
                    ui.postDelayed(this::connectAsync, 200);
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
