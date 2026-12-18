package com.techgenius.tvoslauncher;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Débogage sans fil d'Android 11+ (TV Sony, Google TV…) quand le port 5555 n'est pas ouvert comme
 * sur les Mecool : le launcher s'associe lui-même avec le code affiché par la TV (lu par le service
 * d'accessibilité), puis se connecte au port TLS annoncé en mDNS et lance « tcpip:5555 ». Le reste
 * du launcher continue ensuite à passer par le 5555, comme avant.
 */
final class AdbSansFil {
    private static final int A_STLS = 0x534c5453;
    private static final int A_CNXN = 0x4e584e43;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final String PREFS = "adb_state";

    private AdbSansFil() {
    }

    static boolean disponible() {
        return Build.VERSION.SDK_INT >= 30;
    }

    static boolean estAssocie(Context c) {
        return c != null && c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("sans_fil_associe", false);
    }

    /** Journal visible dans Réglages → Débogage (5 dernières lignes). */
    static void journal(Context c, String ligne) {
        if (c == null) return;
        try {
            android.content.SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String h = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.FRANCE).format(new java.util.Date());
            String[] old = sp.getString("sans_fil_journal", "").split("\n");
            StringBuilder sb = new StringBuilder(h + " " + ligne);
            for (int i = 0; i < Math.min(old.length, 5); i++) {
                if (!old[i].isEmpty()) sb.append("\n").append(old[i]);
            }
            sp.edit().putString("sans_fil_journal", sb.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    static String diagnostic(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("Android ").append(Build.VERSION.RELEASE).append(disponible() ? "" : " (trop ancien)");
        sb.append(" · ").append(enEthernet(c) ? "Ethernet" : "Wi‑Fi");
        sb.append("\nAccessibilité du launcher : ").append(PowerService.instance != null ? "active" : "INACTIVE");
        sb.append("\nRéglages système autorisés : ").append(LocalAdb.hasWriteSecureSettings(c) ? "oui" : "non");
        sb.append("\nAssocié : ").append(estAssocie(c) ? "oui" : "non");
        long reste = attenteJusqua - System.currentTimeMillis();
        sb.append("\nRecherche du code : ").append(reste > 0 ? "en cours (" + (reste / 60000 + 1) + " min)" : "arrêtée");
        String j = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("sans_fil_journal", "");
        sb.append("\n").append(j.isEmpty() ? "—" : j);
        return sb.toString();
    }

    private static void setAssocie(Context c) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("sans_fil_associe", true).apply();
    }

    static boolean enEthernet(Context c) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
            return nc != null && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
                    && !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Texte de la fenêtre « Débogage ADB nécessaire » sur Android 11+ (validé par Davy). */
    static String texteAide(Context c) {
        String s;
        if (enEthernet(c)) {
            s = "Connexion impossible à l'ADB local sur le port 5555.\n\n"
                    + "La TV est en Ethernet : le débogage sans fil ne marche qu'en Wi‑Fi.\n"
                    + "1. Débranchez le câble réseau et connectez la TV au Wi‑Fi.\n"
                    + "2. Revenez ici et appuyez à nouveau sur Associer.\n"
                    + "3. Une fois l'association faite, vous pouvez rebrancher le câble.";
        } else {
            s = "Connexion impossible à l'ADB local sur le port 5555.\n\n"
                    + "Associez le débogage sans fil (une seule fois) :\n"
                    + "1. Dans les options pour les développeurs, activez « Débogage sans fil ».\n"
                    + "2. Ouvrez « Débogage sans fil » puis « Associer l'appareil avec un code ».\n"
                    + "3. Laissez le code à l'écran : le launcher le lit et s'associe tout seul.";
        }
        if (PowerService.instance == null) {
            s += "\n\nActivez d'abord le service d'accessibilité du launcher : Paramètres → Système → Accessibilité.";
        }
        return s;
    }

    // ------------------------------------------------------------------------------------------
    // Lecture du code à l'écran (service d'accessibilité)
    // ------------------------------------------------------------------------------------------

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Pattern CODE = Pattern.compile("(?<![\\d.:])(\\d{6})(?![\\d.:])");
    private static final Pattern IP_PORT = Pattern.compile("(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{2,5})");
    private static volatile long attenteJusqua = 0L;
    private static volatile boolean enCours = false;
    private static volatile String dernierCodeEssaye = "";
    private static volatile long dernierJournalVide = 0L;

    /** Surveille l'écran pendant 10 minutes pour y lire le code d'association. */
    static void armer(Context c) {
        if (!disponible() || enEthernet(c)) return;
        boolean dejaArme = System.currentTimeMillis() < attenteJusqua;
        attenteJusqua = System.currentTimeMillis() + 10 * 60_000L;
        if (!dejaArme) {
            journal(c, "Recherche du code lancée");
            dernierCodeEssaye = "";
            MAIN.postDelayed(SURVEILLANCE, 1000L);
        }
    }

    private static final Runnable SURVEILLANCE = new Runnable() {
        @Override
        public void run() {
            if (System.currentTimeMillis() > attenteJusqua) return;
            PowerService svc = PowerService.instance;
            if (svc != null && !enCours) {
                try {
                    lireEcran(svc);
                } catch (Throwable ignored) {
                }
            }
            MAIN.postDelayed(this, 1000L);
        }
    };

    private static void lireEcran(PowerService svc) {
        List<String> textes = new ArrayList<>();
        collecter(svc.getRootInActiveWindow(), textes, 0);
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : svc.getWindows()) {
                collecter(w.getRoot(), textes, 0);
            }
        } catch (Throwable ignored) {
        }
        String code = null, ip = null;
        int port = 0;
        for (String t : textes) {
            Matcher m = CODE.matcher(t);
            if (code == null && m.find()) code = m.group(1);
            Matcher p = IP_PORT.matcher(t);
            if (port == 0 && p.find()) {
                ip = p.group(1);
                try {
                    port = Integer.parseInt(p.group(2));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (code == null || port <= 0) {
            long now = System.currentTimeMillis();
            if (now - dernierJournalVide > 20000L) {
                dernierJournalVide = now;
                String apercu = textes.isEmpty() ? "" : " : " + String.join(" | ", textes.subList(0, Math.min(6, textes.size())));
                if (apercu.length() > 160) apercu = apercu.substring(0, 160) + "…";
                journal(svc, textes.size() + " textes lus, " + (code == null ? "pas de code" : "code vu") + ", "
                        + (port <= 0 ? "pas de port" : "port " + port) + apercu);
            }
            return;
        }
        if (code.equals(dernierCodeEssaye)) return;
        dernierCodeEssaye = code;
        journal(svc, "Code lu, port " + port + ", association…");
        enCours = true;
        final Context app = svc.getApplicationContext();
        final String fCode = code, fIp = ip;
        final int fPort = port;
        Toast.makeText(app, "Code lu, association en cours…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = false;
            try {
                associer(app, fIp, fPort, fCode);
                setAssocie(app);
                attenteJusqua = 0L;
                ok = true;
                journal(app, "Association réussie");
            } catch (Throwable e) {
                journal(app, "Échec association : " + e);
            }
            if (!ok) {
                enCours = false;
                MAIN.post(() -> Toast.makeText(app, "Association sans fil impossible. Réessayez avec un nouveau code.", Toast.LENGTH_LONG).show());
                return;
            }
            LocalAdb.grantAllPermissions(app, (success, msg) -> {
                enCours = false;
                journal(app, success ? "Autorisations accordées" : "Autorisations : échec (" + msg + ")");
                MAIN.post(() -> Toast.makeText(app, success
                        ? "Débogage sans fil associé, autorisations accordées."
                        : "Association sans fil impossible. Réessayez avec un nouveau code.", Toast.LENGTH_LONG).show());
            });
        }, "adb-sans-fil").start();
    }

    private static void collecter(AccessibilityNodeInfo n, List<String> out, int profondeur) {
        if (n == null || profondeur > 30 || out.size() > 400) return;
        CharSequence t = n.getText();
        if (t != null && t.length() > 0) out.add(t.toString());
        CharSequence d = n.getContentDescription();
        if (d != null && d.length() > 0) out.add(d.toString());
        for (int i = 0; i < n.getChildCount(); i++) {
            collecter(n.getChild(i), out, profondeur + 1);
        }
    }

    // ------------------------------------------------------------------------------------------
    // Association (port et code affichés par la TV)
    // ------------------------------------------------------------------------------------------

    static void associer(Context c, String ip, int port, String code) throws Exception {
        KeyPair kp = LocalAdb.getOrCreateKeyPair(c);
        SSLContext ctx = contexteTls(kp);
        Exception derniere = null;
        for (String hote : new String[]{"127.0.0.1", ip}) {
            if (hote == null) continue;
            try (Socket brut = new Socket()) {
                brut.connect(new InetSocketAddress(hote, port), 3000);
                brut.setSoTimeout(15000);
                SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(brut, hote, port, true);
                s.setEnabledProtocols(new String[]{"TLSv1.3"});
                s.setUseClientMode(true);
                s.startHandshake();
                echangerAssociation(s, code.getBytes(StandardCharsets.US_ASCII), kp);
                return;
            } catch (Exception e) {
                derniere = e;
            }
        }
        throw derniere != null ? derniere : new Exception("association impossible");
    }

    private static void echangerAssociation(SSLSocket s, byte[] code, KeyPair kp) throws Exception {
        byte[] exporte = exporterCle(s);
        byte[] mdp = new byte[code.length + exporte.length];
        System.arraycopy(code, 0, mdp, 0, code.length);
        System.arraycopy(exporte, 0, mdp, code.length, exporte.length);

        DataInputStream in = new DataInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();

        AdbSpake2 spake = new AdbSpake2(true, AdbSpake2.NOM_CLIENT, AdbSpake2.NOM_SERVEUR);
        ecrirePaquet(out, 0, spake.genererMessage(mdp, new SecureRandom()));
        byte[] sonMsg = lirePaquet(in, 0);
        byte[] cleSpake = spake.traiterMessage(sonMsg);
        byte[] cleAes = hkdf16(cleSpake, "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII));

        // PeerInfo : type 0 (clé publique adb) + clé au format adb, sur 8192 octets.
        byte[] info = new byte[8192];
        byte[] cle = LocalAdb.encodeAndroidRsaPublicKey((java.security.interfaces.RSAPublicKey) kp.getPublic());
        System.arraycopy(cle, 0, info, 1, Math.min(cle.length, 8191));
        ecrirePaquet(out, 1, aesGcm(Cipher.ENCRYPT_MODE, cleAes, 0, info));
        byte[] reponse = lirePaquet(in, 1);
        aesGcm(Cipher.DECRYPT_MODE, cleAes, 0, reponse); // échoue si le code est faux
    }

    private static byte[] exporterCle(SSLSocket s) throws Exception {
        if (Build.VERSION.SDK_INT >= 31) {
            return android.net.ssl.SSLSockets.exportKeyingMaterial(s, "adb-label\0", null, 64);
        }
        Class<?> k = Class.forName("com.android.org.conscrypt.Conscrypt");
        return (byte[]) k.getMethod("exportKeyingMaterial", SSLSocket.class, String.class, byte[].class, int.class)
                .invoke(null, s, "adb-label\0", null, 64);
    }

    private static void ecrirePaquet(OutputStream out, int type, byte[] data) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(6 + data.length);
        b.put((byte) 1).put((byte) type).putInt(data.length).put(data);
        out.write(b.array());
        out.flush();
    }

    private static byte[] lirePaquet(DataInputStream in, int typeAttendu) throws Exception {
        int version = in.readUnsignedByte();
        int type = in.readUnsignedByte();
        int taille = in.readInt();
        if (version != 1 || type != typeAttendu || taille <= 0 || taille > 16384) {
            throw new Exception("association : réponse inattendue");
        }
        byte[] d = new byte[taille];
        in.readFully(d);
        return d;
    }

    private static byte[] hkdf16(byte[] ikm, byte[] info) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        byte[] t = mac.doFinal();
        byte[] out = new byte[16];
        System.arraycopy(t, 0, out, 0, 16);
        return out;
    }

    private static byte[] aesGcm(int mode, byte[] cle, long sequence, byte[] data) throws Exception {
        byte[] nonce = new byte[12];
        for (int i = 0; i < 8; i++) nonce[i] = (byte) (sequence >>> (8 * i));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(cle, "AES"), new GCMParameterSpec(128, nonce));
        return c.doFinal(data);
    }

    // ------------------------------------------------------------------------------------------
    // Connexion au port TLS puis « tcpip:5555 »
    // ------------------------------------------------------------------------------------------

    /**
     * Ouvre le port 5555 grâce au débogage sans fil déjà associé. Rallume le débogage sans fil si le
     * launcher en a le droit (Wi‑Fi seulement). Renvoie vrai si le 5555 répond ensuite.
     */
    static boolean ouvrirPort5555(Context c) {
        if (!disponible() || c == null) return false;
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            if (LocalAdb.hasWriteSecureSettings(c) && !enEthernet(c)
                    && Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 0) {
                Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1);
                Settings.Global.putInt(cr, "adb_wifi_enabled", 1);
                Thread.sleep(2500L);
            }
        } catch (Throwable ignored) {
        }
        Set<Integer> ports = new LinkedHashSet<>(chercherPorts(c, "_adb-tls-connect._tcp", 6000));
        if (ports.isEmpty()) ports.addAll(balayerPorts(c));
        journal(c, "Ports de connexion trouvés : " + (ports.isEmpty() ? "aucun" : ports.toString()));
        for (int port : ports) {
            try {
                envoyerTcpip(c, port);
                for (int i = 0; i < 20; i++) {
                    Thread.sleep(400L);
                    if (LocalAdb.isPortOpen("127.0.0.1", 5555, 400)) {
                        journal(c, "Port 5555 ouvert");
                        return true;
                    }
                }
                journal(c, "tcpip envoyé, 5555 toujours fermé");
            } catch (Throwable e) {
                journal(c, "Échec connexion port " + port + " : " + e);
            }
        }
        return false;
    }

    private static void envoyerTcpip(Context c, int port) throws Exception {
        KeyPair kp = LocalAdb.getOrCreateKeyPair(c);
        try (Socket brut = new Socket()) {
            brut.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            brut.setSoTimeout(10000);
            DataInputStream in0 = new DataInputStream(brut.getInputStream());
            LocalAdb.sendPacket(brut.getOutputStream(), A_CNXN, 0x01000001, 1024 * 1024, "host::\0".getBytes(StandardCharsets.UTF_8));
            LocalAdb.Packet p = LocalAdb.readPacket(in0);
            if (p.command != A_STLS) throw new Exception("pas de STLS");
            LocalAdb.sendPacket(brut.getOutputStream(), A_STLS, 0x01000000, 0, null);
            SSLSocket s = (SSLSocket) contexteTls(kp).getSocketFactory().createSocket(brut, "127.0.0.1", port, true);
            s.setEnabledProtocols(new String[]{"TLSv1.3"});
            s.setUseClientMode(true);
            s.startHandshake();
            DataInputStream in = new DataInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            p = LocalAdb.readPacket(in);
            if (p.command != A_CNXN) throw new Exception("pas de CNXN");
            LocalAdb.sendPacket(out, A_OPEN, 1, 0, "tcpip:5555\0".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 6; i++) {
                p = LocalAdb.readPacket(in);
                if (p.command == A_WRTE) LocalAdb.sendPacket(out, A_OKAY, 1, p.arg0, null);
                if (p.command == A_CLSE) break;
            }
        }
    }

    /** Ports annoncés en mDNS par la TV elle-même (essayés ensuite sur 127.0.0.1). */
    private static List<Integer> chercherPorts(Context c, String type, long delaiMs) {
        final List<Integer> ports = Collections.synchronizedList(new ArrayList<>());
        final NsdManager nsd = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return ports;
        final List<NsdServiceInfo> trouves = Collections.synchronizedList(new ArrayList<>());
        NsdManager.DiscoveryListener l = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceLost(NsdServiceInfo s) { }
            @Override public void onServiceFound(NsdServiceInfo s) { trouves.add(s); }
        };
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l);
            Thread.sleep(delaiMs / 2);
            List<NsdServiceInfo> copie;
            synchronized (trouves) {
                copie = new ArrayList<>(trouves);
            }
            for (NsdServiceInfo s : copie) {
                CountDownLatch fin = new CountDownLatch(1);
                nsd.resolveService(s, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo si, int e) { fin.countDown(); }
                    @Override public void onServiceResolved(NsdServiceInfo si) {
                        if (si.getPort() > 0) ports.add(si.getPort());
                        fin.countDown();
                    }
                });
                fin.await(delaiMs / 2, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                nsd.stopServiceDiscovery(l);
            } catch (Throwable ignored) {
            }
        }
        return new ArrayList<>(ports);
    }

    /** Secours si le mDNS ne répond pas : cherche sur 127.0.0.1 le port qui répond « STLS ». */
    private static List<Integer> balayerPorts(Context c) {
        final List<Integer> ouverts = Collections.synchronizedList(new ArrayList<>());
        final int debut = 30000, fin = 65535, fils = 64;
        List<Thread> ts = new ArrayList<>();
        for (int f = 0; f < fils; f++) {
            final int k = f;
            Thread t = new Thread(() -> {
                for (int port = debut + k; port <= fin; port += fils) {
                    if (LocalAdb.isPortOpen("127.0.0.1", port, 150)) ouverts.add(port);
                }
            });
            t.start();
            ts.add(t);
        }
        for (Thread t : ts) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
            }
        }
        List<Integer> adb = new ArrayList<>();
        for (int port : new ArrayList<>(ouverts)) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 500);
                s.setSoTimeout(800);
                LocalAdb.sendPacket(s.getOutputStream(), A_CNXN, 0x01000001, 1024 * 1024, "host::\0".getBytes(StandardCharsets.UTF_8));
                if (LocalAdb.readPacket(new DataInputStream(s.getInputStream())).command == A_STLS) adb.add(port);
            } catch (Throwable ignored) {
            }
        }
        return adb;
    }

    // ------------------------------------------------------------------------------------------
    // TLS : certificat auto-signé avec la clé RSA adb du launcher
    // ------------------------------------------------------------------------------------------

    private static volatile X509Certificate certificat;

    private static SSLContext contexteTls(KeyPair kp) throws Exception {
        final X509Certificate cert = certificat(kp);
        final PrivateKey cle = kp.getPrivate();
        X509ExtendedKeyManager km = new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String t, Principal[] i) { return new String[]{"adb"}; }
            @Override public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return "adb"; }
            @Override public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) { return "adb"; }
            @Override public String[] getServerAliases(String t, Principal[] i) { return null; }
            @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return null; }
            @Override public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[]{cert}; }
            @Override public PrivateKey getPrivateKey(String a) { return cle; }
        };
        X509TrustManager tm = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] ch, String a) { }
            @Override public void checkServerTrusted(X509Certificate[] ch, String a) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());
        return ctx;
    }

    private static X509Certificate certificat(KeyPair kp) throws Exception {
        if (certificat != null) return certificat;
        byte[] algo = der(0x30, concat(der(0x06, new byte[]{0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b}), der(0x05, new byte[0])));
        byte[] nom = der(0x30, der(0x31, der(0x30, concat(der(0x06, new byte[]{0x55, 0x04, 0x03}),
                der(0x0c, "tvoslauncher".getBytes(StandardCharsets.US_ASCII))))));
        byte[] validite = der(0x30, concat(der(0x17, "200101000000Z".getBytes(StandardCharsets.US_ASCII)),
                der(0x17, "491231235959Z".getBytes(StandardCharsets.US_ASCII))));
        byte[] tbs = der(0x30, concat(
                der(0xa0, der(0x02, new byte[]{2})),
                der(0x02, BigInteger.valueOf(System.currentTimeMillis()).toByteArray()),
                algo, nom, validite, nom,
                kp.getPublic().getEncoded()));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(kp.getPrivate());
        sig.update(tbs);
        byte[] signature = sig.sign();
        byte[] bits = new byte[signature.length + 1];
        System.arraycopy(signature, 0, bits, 1, signature.length);
        byte[] cert = der(0x30, concat(tbs, algo, der(0x03, bits)));
        certificat = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(cert));
        return certificat;
    }

    private static byte[] der(int tag, byte[] v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int n = v.length;
        if (n < 128) {
            o.write(n);
        } else if (n < 256) {
            o.write(0x81);
            o.write(n);
        } else {
            o.write(0x82);
            o.write(n >> 8);
            o.write(n & 0xff);
        }
        o.write(v, 0, n);
        return o.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }
}
