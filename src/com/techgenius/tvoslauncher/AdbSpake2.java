package com.techgenius.tvoslauncher;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * SPAKE2 sur edwards25519, identique à celui de BoringSSL (spake25519) utilisé par adbd pour
 * l'association du débogage sans fil (Android 11+). Le launcher joue le rôle « alice » (client adb).
 * Java pur, sans dépendance : quelques multiplications scalaires par association, la vitesse suffit.
 */
final class AdbSpake2 {
    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger L = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger SQRT_M1 = BigInteger.valueOf(2)
            .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
    private static final BigInteger TWO = BigInteger.valueOf(2);

    // Points M et N de BoringSSL (spake25519.cc), encodés.
    private static final String M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e";
    private static final String N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778";

    static final byte[] NOM_CLIENT = "adb pair client\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    static final byte[] NOM_SERVEUR = "adb pair server\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private final boolean alice;
    private final byte[] monNom, sonNom;
    private BigInteger clePrivee;
    private BigInteger scalaireMdp;
    private byte[] hashMdp;
    private byte[] monMsg;

    AdbSpake2(boolean alice, byte[] monNom, byte[] sonNom) {
        this.alice = alice;
        this.monNom = monNom;
        this.sonNom = sonNom;
    }

    /** Message à envoyer (32 octets). */
    byte[] genererMessage(byte[] motDePasse, SecureRandom rnd) throws Exception {
        byte[] tmp = new byte[64];
        rnd.nextBytes(tmp);
        clePrivee = le(tmp).mod(L).shiftLeft(3);
        Point pub = Point.BASE.mul(clePrivee);

        hashMdp = MessageDigest.getInstance("SHA-512").digest(motDePasse);
        BigInteger s = le(hashMdp).mod(L);
        // Même « correction » que BoringSSL : on ajoute des multiples de l pour obtenir un multiple de 8.
        BigInteger ordre = L;
        if (s.testBit(0)) s = s.add(ordre);
        ordre = ordre.shiftLeft(1);
        if (s.testBit(1)) s = s.add(ordre);
        ordre = ordre.shiftLeft(1);
        if (s.testBit(2)) s = s.add(ordre);
        scalaireMdp = s;

        Point masque = Point.decode(hex(alice ? M_HEX : N_HEX)).mul(scalaireMdp);
        monMsg = pub.add(masque).encode();
        return monMsg.clone();
    }

    /** Clé partagée (64 octets) à partir du message de l'autre. */
    byte[] traiterMessage(byte[] sonMsg) throws Exception {
        if (sonMsg == null || sonMsg.length != 32) throw new Exception("SPAKE2 : message invalide");
        Point qEtoile = Point.decode(sonMsg);
        if (qEtoile == null) throw new Exception("SPAKE2 : point invalide");
        Point sonMasque = Point.decode(hex(alice ? N_HEX : M_HEX)).mul(scalaireMdp);
        Point q = qEtoile.add(sonMasque.negate());
        byte[] dh = q.mul(clePrivee).encode();

        MessageDigest sha = MessageDigest.getInstance("SHA-512");
        if (alice) {
            avecLongueur(sha, monNom);
            avecLongueur(sha, sonNom);
            avecLongueur(sha, monMsg);
            avecLongueur(sha, sonMsg);
        } else {
            avecLongueur(sha, sonNom);
            avecLongueur(sha, monNom);
            avecLongueur(sha, sonMsg);
            avecLongueur(sha, monMsg);
        }
        avecLongueur(sha, dh);
        avecLongueur(sha, hashMdp);
        return sha.digest();
    }

    private static void avecLongueur(MessageDigest sha, byte[] data) {
        long l = data.length;
        byte[] len = new byte[8];
        for (int i = 0; i < 8; i++) {
            len[i] = (byte) (l & 0xff);
            l >>>= 8;
        }
        sha.update(len);
        sha.update(data);
    }

    static BigInteger le(byte[] b) {
        byte[] be = new byte[b.length + 1];
        for (int i = 0; i < b.length; i++) be[b.length - i] = b[i];
        return new BigInteger(be);
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    /** Point d'edwards25519 en coordonnées étendues (X:Y:Z:T). */
    static final class Point {
        final BigInteger x, y, z, t;
        static final Point ZERO = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
        static final Point BASE;

        static {
            BigInteger by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
            BigInteger bx = recoverX(by, false);
            BASE = new Point(bx, by, BigInteger.ONE, bx.multiply(by).mod(P));
        }

        Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.t = t;
        }

        Point add(Point o) {
            BigInteger a = y.subtract(x).multiply(o.y.subtract(o.x)).mod(P);
            BigInteger b = y.add(x).multiply(o.y.add(o.x)).mod(P);
            BigInteger c = TWO.multiply(D).multiply(t).multiply(o.t).mod(P);
            BigInteger dd = TWO.multiply(z).multiply(o.z).mod(P);
            BigInteger e = b.subtract(a), f = dd.subtract(c), g = dd.add(c), h = b.add(a);
            return new Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P));
        }

        Point negate() {
            return new Point(P.subtract(x).mod(P), y, z, P.subtract(t).mod(P));
        }

        Point mul(BigInteger k) {
            Point r = ZERO;
            for (int i = k.bitLength() - 1; i >= 0; i--) {
                r = r.add(r);
                if (k.testBit(i)) r = r.add(this);
            }
            return r;
        }

        byte[] encode() {
            BigInteger zi = z.modInverse(P);
            BigInteger ax = x.multiply(zi).mod(P), ay = y.multiply(zi).mod(P);
            byte[] out = new byte[32];
            byte[] be = ay.toByteArray();
            for (int i = 0; i < 32 && i < be.length; i++) out[i] = be[be.length - 1 - i];
            if (ax.testBit(0)) out[31] |= (byte) 0x80;
            return out;
        }

        static Point decode(byte[] s) {
            byte[] c = s.clone();
            boolean signe = (c[31] & 0x80) != 0;
            c[31] &= 0x7f;
            BigInteger yy = le(c);
            if (yy.compareTo(P) >= 0) return null;
            BigInteger xx = recoverX(yy, signe);
            if (xx == null) return null;
            return new Point(xx, yy, BigInteger.ONE, xx.multiply(yy).mod(P));
        }

        private static BigInteger recoverX(BigInteger y, boolean signe) {
            BigInteger y2 = y.multiply(y).mod(P);
            BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
            BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
            BigInteger x2 = u.multiply(v.modInverse(P)).mod(P);
            if (x2.signum() == 0) return signe ? null : BigInteger.ZERO;
            BigInteger x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P);
            if (!x.multiply(x).subtract(x2).mod(P).equals(BigInteger.ZERO)) x = x.multiply(SQRT_M1).mod(P);
            if (!x.multiply(x).subtract(x2).mod(P).equals(BigInteger.ZERO)) return null;
            if (x.testBit(0) != signe) x = P.subtract(x);
            return x;
        }
    }
}
