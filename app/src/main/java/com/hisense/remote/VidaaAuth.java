package com.hisense.remote;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Collection;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;

/**
 * Generazione delle credenziali MQTT "dinamiche" usate dai firmware VIDAA recenti.
 * Algoritmo pubblicato dal progetto open source pyvidaa (licenza MIT).
 */
public final class VidaaAuth {

    public enum Method { MODERN, MIDDLE, LEGACY, STATIC }

    public static final String STATIC_USER = "hisenseservice";
    public static final String STATIC_PASS = "multimqttservice";

    private static final String PATTERN = "38D65DC30F45109A369A86FCE866A85B";
    private static final String SUFFIX_MODERN = "h!i@s#$v%i^d&a*a";
    private static final String SUFFIX_LEGACY = "h*i&s%e!r^v0i1c9";
    private static final long TIME_XOR = 0x569814772b03a968L;
    private static final String BRAND = "his";

    public static final class Creds {
        public final String clientId, username, password;
        public final Method method;

        Creds(Method method, String clientId, String username, String password) {
            this.method = method;
            this.clientId = clientId;
            this.username = username;
            this.password = password;
        }
    }

    private VidaaAuth() {}

    /**
     * @param uuid identificativo del telefono in formato MAC (aa:bb:cc:dd:ee:ff)
     * @param staticClientId client id usato con il metodo STATIC
     */
    public static Creds generate(Method method, String uuid, String staticClientId, long timeSec) {
        if (method == Method.STATIC) {
            return new Creds(method, staticClientId, STATIC_USER, STATIC_PASS);
        }
        String race = md5(PATTERN + "$" + uuid).substring(0, 6);
        String clientId = uuid + "$" + BRAND + "$" + race + "_vidaacommon_001";
        String username = method == Method.LEGACY
                ? BRAND + "$" + timeSec
                : BRAND + "$" + (timeSec ^ TIME_XOR);
        String suffix = method == Method.MODERN ? SUFFIX_MODERN : SUFFIX_LEGACY;
        int remainder = sumDigits(timeSec) % 10;
        String value = md5(BRAND + remainder + suffix).substring(0, 6);
        String password = md5(timeSec + "$" + value);
        return new Creds(method, clientId, username, password);
    }

    static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02X", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static int sumDigits(long n) {
        int s = 0;
        for (char c : Long.toString(Math.abs(n)).toCharArray()) s += c - '0';
        return s;
    }

    // ------------------------------------------------------ Versione protocollo

    /** Scarica il descrittore UPnP della TV (contiene versione del protocollo e MAC), o null. */
    public static String fetchDescriptor(String host) {
        for (int port : new int[]{38400, 18400}) {
            try {
                URL url = new URL("http://" + host + ":" + port + "/MediaServer/rendererdevicedesc.xml");
                HttpURLConnection c = (HttpURLConnection) url.openConnection();
                c.setConnectTimeout(2500);
                c.setReadTimeout(2500);
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream b = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                    return b.toString("UTF-8");
                } finally {
                    c.disconnect();
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** Versione del protocollo letta dal descrittore, o -1. */
    public static int parseProtocol(String xml) {
        if (xml == null) return -1;
        Matcher m = Pattern.compile("transport_protocol\\s*(?:>|[=:])\\s*(\\d+)",
                Pattern.CASE_INSENSITIVE).matcher(xml);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** Indirizzi MAC della TV (mac, macEthernet, macWifi) letti dal descrittore. */
    public static java.util.List<String> parseMacs(String xml) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (xml == null) return out;
        Matcher m = Pattern.compile("\\b(?:mac|macEthernet|macWifi)\\s*=\\s*([0-9A-Fa-f:\\-]{12,17})")
                .matcher(xml);
        while (m.find()) {
            String hex = m.group(1).replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.US);
            if (hex.length() != 12 || hex.equals("000000000000")) continue;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i += 2) {
                if (i > 0) sb.append(':');
                sb.append(hex, i, i + 2);
            }
            if (!out.contains(sb.toString())) out.add(sb.toString());
        }
        return out;
    }

    // --------------------------------------------------- Certificato client

    /**
     * Crea i KeyManager da un certificato PEM e da una chiave privata PEM (PKCS#8 o PKCS#1),
     * per i modelli che richiedono il certificato client dell'app ufficiale.
     */
    public static KeyManager[] keyManagers(String certPem, String keyPem) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> chain = cf.generateCertificates(
                new java.io.ByteArrayInputStream(certPem.getBytes(StandardCharsets.US_ASCII)));
        if (chain.isEmpty()) throw new IllegalArgumentException("certificato non valido");

        PrivateKey key = parseKey(keyPem);
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("client", key, new char[0], chain.toArray(new Certificate[0]));
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        return kmf.getKeyManagers();
    }

    private static PrivateKey parseKey(String pem) throws Exception {
        boolean pkcs1 = pem.contains("BEGIN RSA PRIVATE KEY");
        String b64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        byte[] der = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
        if (pkcs1) der = wrapPkcs1(der);
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(spec);
        } catch (Exception e) {
            return KeyFactory.getInstance("EC").generatePrivate(spec);
        }
    }

    /** Converte una chiave RSA PKCS#1 in PKCS#8. */
    private static byte[] wrapPkcs1(byte[] pkcs1) {
        byte[] algId = {0x30, 0x0D, 0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86,
                (byte) 0xF7, 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00};
        byte[] version = {0x02, 0x01, 0x00};
        byte[] octet = der(0x04, pkcs1);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(version, 0, version.length);
        body.write(algId, 0, algId.length);
        body.write(octet, 0, octet.length);
        return der(0x30, body.toByteArray());
    }

    private static byte[] der(int tag, byte[] content) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(tag);
        int len = content.length;
        if (len < 128) {
            b.write(len);
        } else if (len < 256) {
            b.write(0x81); b.write(len);
        } else if (len < 65536) {
            b.write(0x82); b.write(len >> 8); b.write(len & 0xFF);
        } else {
            b.write(0x83); b.write(len >> 16); b.write((len >> 8) & 0xFF); b.write(len & 0xFF);
        }
        b.write(content, 0, content.length);
        return b.toByteArray();
    }
}
