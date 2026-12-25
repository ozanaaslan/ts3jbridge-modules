package com.github.ozanaaslan.ts3jbridge.direct;

/** Somebody on a server, as TeamSpeak knows them. The name can contain anything. */
public record Person(long server, int id, String uid, String name) {

    /** The unique ID of the client alone, as in the contacts; {@link #uid()} also names the server. */
    public String clientUid() {
        int slash = uid.indexOf("=/"); // both parts are Base64, which has slashes itself
        return slash < 0 ? uid : uid.substring(slash + 2);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Person p && p.server == server && p.id == id && p.uid.equals(uid);
    }

    @Override
    public int hashCode() {
        return 31 * id + uid.hashCode();
    }
}
