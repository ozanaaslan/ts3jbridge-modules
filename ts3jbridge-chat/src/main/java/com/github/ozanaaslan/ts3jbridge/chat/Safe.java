package com.github.ozanaaslan.ts3jbridge.chat;

import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * An encrypted connection on top of a direct one. That one is encrypted too, but the two find each other through the
 * TeamSpeak server, which could put itself between them. Here everybody has a key of their own that stays the same, so
 * a stranger in between would have another key, and the user can notice (see {@link Keys}).
 *
 * <p>Both send a new X25519 key and their lasting Ed25519 key. Then both sign everything that was said so far, with the
 * TeamSpeak identities of both. The keys for the messages (AES-256-GCM, one for each direction) come from the X25519
 * keys only, so messages of the past stay secret even if a lasting key is stolen.
 */
final class Safe implements Line {

    private static final byte[] NAME = "ts3jbridge/chat/1".getBytes(StandardCharsets.US_ASCII);
    private static final int KEY = 44; // both kinds of key in their usual encoding

    /** The user's own lasting key. */
    record Identity(PrivateKey secret, PublicKey open) {

        static Identity create() {
            try {
                KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                return new Identity(pair.getPrivate(), pair.getPublic());
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        byte[] save() {
            byte[] s = secret.getEncoded();
            return ByteBuffer.allocate(KEY + s.length).put(open.getEncoded()).put(s).array();
        }

        static Identity load(byte[] saved) throws GeneralSecurityException {
            KeyFactory f = KeyFactory.getInstance("Ed25519");
            return new Identity(f.generatePrivate(new PKCS8EncodedKeySpec(Arrays.copyOfRange(saved, KEY, saved.length))),
                    f.generatePublic(new X509EncodedKeySpec(Arrays.copyOf(saved, KEY))));
        }
    }

    private final Line line;
    private final byte[] theirs;
    private final SecretKeySpec outKey;
    private final SecretKeySpec inKey;
    private long out;
    private long in;

    private Safe(Line line, byte[] theirs, SecretKeySpec outKey, SecretKeySpec inKey) {
        this.line = line;
        this.theirs = theirs;
        this.outKey = outKey;
        this.inKey = inKey;
    }

    /**
     * Greets the other side. Blocks; closes the line if anything is wrong.
     *
     * @param caller whether the user's side asked for the connection; the other side says the opposite
     * @param me the user as the other person knows them, {@link Person#uid()}
     */
    static Safe open(Line line, Identity identity, boolean caller, String me) throws IOException {
        try {
            KeyPair fresh = KeyPairGenerator.getInstance("X25519").generateKeyPair();
            byte[] mine = join(fresh.getPublic().getEncoded(), identity.open.getEncoded());
            line.write(mine);
            byte[] other = line.read();
            if (other.length != 2 * KEY || Arrays.equals(other, mine)) {
                throw new IOException("Unknown greeting");
            }
            byte[] theirs = Arrays.copyOfRange(other, KEY, 2 * KEY);
            String them = line.person().uid();
            byte[] said = sha(NAME, caller ? mine : other, caller ? other : mine, sha(text(caller ? me : them)), sha(text(caller ? them : me)));

            KeyAgreement agreement = KeyAgreement.getInstance("X25519");
            agreement.init(fresh.getPrivate());
            agreement.doPhase(KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(Arrays.copyOf(other, KEY))), true);
            byte[] secret = mac(said, agreement.generateSecret());
            SecretKeySpec first = new SecretKeySpec(mac(secret, join(NAME, new byte[] {1})), "AES");
            SecretKeySpec second = new SecretKeySpec(mac(secret, join(NAME, new byte[] {2})), "AES");
            Safe safe = new Safe(line, theirs, caller ? first : second, caller ? second : first);

            Signature sign = Signature.getInstance("Ed25519");
            sign.initSign(identity.secret);
            sign.update((byte) (caller ? 1 : 2));
            sign.update(said);
            safe.write(sign.sign());
            Signature check = Signature.getInstance("Ed25519");
            check.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(theirs)));
            check.update((byte) (caller ? 2 : 1));
            check.update(said);
            if (!check.verify(safe.read())) {
                throw new IOException("Wrong signature");
            }
            return safe;
        } catch (GeneralSecurityException | RuntimeException e) {
            line.close();
            throw new IOException("The encryption failed", e);
        } catch (IOException e) {
            line.close();
            throw e;
        }
    }

    /** The other person's lasting key. They have proved that it is theirs. */
    byte[] theirKey() {
        return theirs;
    }

    @Override
    public Person person() {
        return line.person();
    }

    @Override
    public synchronized void write(byte[] message) throws IOException {
        line.write(crypt(Cipher.ENCRYPT_MODE, outKey, out++, message));
    }

    /** Only one thread may read. */
    @Override
    public byte[] read() throws IOException {
        byte[] message = line.read();
        try {
            return crypt(Cipher.DECRYPT_MODE, inKey, in++, message);
        } catch (IOException e) {
            line.close(); // changed, missing or repeated
            throw e;
        }
    }

    @Override
    public void close() {
        line.close();
    }

    private static byte[] crypt(int mode, SecretKeySpec key, long number, byte[] data) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(number).array())); // never twice: each connection has new keys
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IOException("The message is damaged", e);
        }
    }

    // ---- small parts

    static byte[] text(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] join(byte[]... parts) {
        ByteBuffer all = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(p -> p.length).sum());
        for (byte[] p : parts) {
            all.put(p);
        }
        return all.array();
    }

    static byte[] sha(byte[]... parts) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(join(parts));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] mac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
