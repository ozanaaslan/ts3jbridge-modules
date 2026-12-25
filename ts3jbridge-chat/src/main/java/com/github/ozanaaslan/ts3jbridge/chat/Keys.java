package com.github.ozanaaslan.ts3jbridge.chat;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

/**
 * Remembers the lasting key of everybody. The first one is believed; later ones have to be the same. Two people who
 * want to be sure from the start compare their {@link #number}.
 */
final class Keys {

    enum Trust {
        /** The first contact. */
        NEW,
        KNOWN,
        /** Both have compared the number. */
        VERIFIED,
        /** Another key than before: a new installation, or somebody who pretends to be this person. */
        CHANGED
    }

    private final Safe.Identity own;
    private final UnaryOperator<String> load; // name to text, null if there is none
    private final BiConsumer<String, String> save;

    Keys(Safe.Identity own, UnaryOperator<String> load, BiConsumer<String, String> save) {
        this.own = own;
        this.load = load;
        this.save = save;
    }

    Safe.Identity own() {
        return own;
    }

    private static String name(String uid) {
        return "key." + HexFormat.of().formatHex(uid.getBytes(StandardCharsets.UTF_8));
    }

    Trust check(String uid, byte[] key) {
        String known = load.apply(name(uid));
        if (known == null || known.isEmpty()) {
            return Trust.NEW;
        }
        String text = Base64.getEncoder().encodeToString(key);
        return known.equals(text + "+") ? Trust.VERIFIED : known.equals(text) ? Trust.KNOWN : Trust.CHANGED;
    }

    void remember(String uid, byte[] key, boolean verified) {
        save.accept(name(uid), Base64.getEncoder().encodeToString(key) + (verified ? "+" : ""));
    }

    /** Eight groups of five digits: the same for both people, and only if nobody is in between. */
    String number(byte[] theirs) {
        byte[] mine = own.open().getEncoded();
        boolean first = Arrays.compare(mine, theirs) < 0;
        byte[] sum = Safe.sha(Safe.text("ts3jbridge/chat/number"), first ? mine : theirs, first ? theirs : mine);
        String digits = new BigInteger(1, sum).mod(BigInteger.TEN.pow(40)).toString();
        return ("0".repeat(40 - digits.length()) + digits).replaceAll("(.{5})(?=.)", "$1 ");
    }
}
