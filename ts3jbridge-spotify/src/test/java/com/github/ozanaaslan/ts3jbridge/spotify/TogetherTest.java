package com.github.ozanaaslan.ts3jbridge.spotify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Several users with a pretended TeamSpeak and pretended Spotify apps. */
class TogetherTest {

    private static final Song ONE = song("1", 3, "One");
    private static final Song TWO = song("2", 40, "Two");
    private static final Song LOCAL = new Song("", 0, "My own file", "", "", 100_000);

    private long clock = 1_000_000;
    private int sent;
    private final Map<String, User> users = new LinkedHashMap<>();
    private final User anna = new User("Anna");
    private final User ben = new User("Ben");

    private static Song song(String digit, int number, String title) {
        return new Song(digit.repeat(22), number, title, "Somebody", "Album " + digit, 180_000);
    }

    private final class User implements Together.World<String>, Player {
        final String name;
        final Together<String> together = new Together<>(this);
        final List<String> did = new ArrayList<>();
        final List<String> told = new ArrayList<>();
        String channel = "Lobby";
        final java.util.Set<String> out = new java.util.HashSet<>();
        final java.util.Set<String> blocked = new java.util.HashSet<>();
        Playback spotify;
        Playback starting;
        boolean slow;
        String problem;

        User(String name) {
            this.name = name;
            users.put(name, this);
        }

        void hear(Song song, boolean playing, long position) {
            spotify = new Playback(song, playing, position, clock);
        }

        void others(Consumer<User> action) {
            users.values().stream().filter(u -> u != this && u.channel.equals(channel)).forEach(action);
        }

        @Override public long now() { return clock; }
        @Override public void sendToChannel(String text) { sent++; others(u -> u.together.message(name, text)); }
        @Override public void sendTo(String person, String text) { sent++; users.get(person).together.message(name, text); }
        @Override public boolean isHere(String person) { return users.containsKey(person) && users.get(person).channel.equals(channel); }
        @Override public Object place() { return channel; }
        @Override public List<String> here() { return users.values().stream().filter(u -> u != this && u.channel.equals(channel)).map(u -> u.name).toList(); }
        @Override public boolean allows(String person) { return !out.contains(person) && !blocked.contains(person); }
        @Override public boolean blocks(String person) { return blocked.contains(person); }
        @Override public String name(String person) { return person; }
        @Override public Player player() { return this; }
        @Override public void tell(String text) { told.add(text); }

        @Override public void play() { did.add("play"); hear(spotify.song(), true, spotify.positionAt(clock)); }
        @Override public void pause() { did.add("pause"); hear(spotify.song(), false, spotify.positionAt(clock)); }
        @Override public void seek(long to) { did.add("seek"); hear(spotify.song(), spotify.playing(), to); }
        @Override public void start(Playback wanted) { did.add("start " + wanted.song().title()); starting = new Playback(wanted.song(), wanted.playing(), wanted.positionAt(clock), clock); if (!slow) finish(); }
        @Override public void close() { }

        void finish() {
            Playback s = starting;
            starting = null;
            if (problem == null) {
                spotify = s;
            }
            pendingAnswer = true;
        }

        boolean pendingAnswer;
    }

    /** Time passes in steps of 300 ms, as with the real helper. */
    private void pass(long ms) {
        for (long end = clock + ms; clock < end; ) {
            clock += 300;
            for (User u : users.values()) {
                if (u.pendingAnswer) {
                    u.pendingAnswer = false;
                    u.together.started(u.problem);
                }
                u.together.playback(u.spotify == null ? null : new Playback(u.spotify.song(), u.spotify.playing(), u.spotify.positionAt(clock), clock));
            }
        }
    }

    private void assertInTime() {
        assertEquals(anna.spotify.song(), ben.spotify.song());
        assertEquals(anna.spotify.playing(), ben.spotify.playing());
        assertTrue(Math.abs(anna.spotify.positionAt(clock) - ben.spotify.positionAt(clock)) <= Together.TOLERANCE);
    }

    private void listening() {
        anna.hear(ONE, true, 30_000);
        ben.hear(LOCAL, false, 0);
        anna.together.share(true);
        pass(3000);
        ben.together.listenTo("Anna");
        pass(900);
        assertInTime();
    }

    @Test
    void nothingIsSentUnlessShared() {
        anna.hear(ONE, true, 0);
        pass(5000);
        assertTrue(ben.together.hosts().isEmpty());
    }

    @Test
    void whoIsLeftOutSeesNothingAndIsLetInAgain() {
        User chris = new User("Chris");
        anna.out.add("Ben");
        anna.hear(ONE, true, 30_000);
        anna.together.share(true);
        pass(3000);
        assertTrue(ben.together.hosts().isEmpty());
        assertEquals(java.util.Set.of("Anna"), chris.together.hosts().keySet());
        anna.together.message("Ben", Message.of(Message.Kind.ASK));
        anna.together.message("Ben", Message.of(Message.Kind.JOIN));
        assertTrue(ben.together.hosts().isEmpty() && anna.together.listeners().isEmpty());
        anna.out.clear();
        anna.together.audienceChanged("Ben");
        pass(3000);
        assertEquals(java.util.Set.of("Anna"), ben.together.hosts().keySet());
    }

    @Test
    void aBlockedPersonIsThrownOutAndNotShown() {
        listening();
        anna.blocked.add("Ben");
        pass(600);
        assertTrue(anna.together.listeners().isEmpty());
        assertEquals(null, ben.together.leader());
        assertTrue(ben.together.hosts().isEmpty());
        anna.together.share(false);
        ben.together.share(true);
        pass(3000);
        assertTrue(anna.together.hosts().isEmpty());
    }

    @Test
    void followsSkippingPausingAndSeeking() {
        listening();
        assertEquals(List.of("start One"), ben.did);
        assertEquals(List.of("Ben listens along with you."), anna.told);
        ben.did.clear();
        anna.hear(TWO, true, 0);
        pass(2100);
        assertInTime();
        anna.pause();
        pass(2100);
        assertInTime();
        anna.play();
        pass(2100);
        anna.seek(90_000);
        pass(2100);
        assertInTime();
        assertEquals(List.of("start Two", "pause", "play", "seek"), ben.did);
        pass(60_000);
        assertEquals(4, ben.did.size(), "nothing to correct while both play");
    }

    @Test
    void doesNotTouchASongThatIsAlreadyInTime() {
        anna.hear(ONE, true, 30_000);
        ben.hear(ONE, true, 30_500);
        anna.together.share(true);
        pass(3000);
        ben.together.listenTo("Anna");
        pass(35_000);
        assertEquals(List.of(), ben.did);
    }

    @Test
    void catchesUpWithWhatHappenedWhileASongStarted() {
        listening();
        ben.slow = true;
        anna.hear(TWO, true, 0);
        pass(2100);
        anna.pause();
        pass(2100);
        ben.finish();
        pass(900);
        assertInTime();
        assertFalse(ben.spotify.playing());
    }

    @Test
    void skippingQuicklySendsOnlyTheLastSong() {
        listening();
        int before = sent;
        for (int i = 0; i < 10; i++) {
            anna.hear(i % 2 == 0 ? TWO : ONE, true, 0);
            pass(300);
        }
        anna.hear(TWO, true, 0);
        pass(2100);
        assertInTime();
        assertTrue(sent - before <= 2, "messages: " + (sent - before));
    }

    @Test
    void aSongThatIsNotFoundIsTriedOnlyOnce() {
        listening();
        ben.did.clear();
        ben.problem = "not-found";
        anna.hear(TWO, true, 0);
        pass(70_000);
        assertEquals(List.of("start Two"), ben.did);
        assertEquals(1, ben.told.size());
        ben.problem = null;
        anna.hear(ONE, true, 0);
        pass(3000);
        assertInTime();
    }

    @Test
    void endsWhenOneOfThemLeaves() {
        listening();
        anna.channel = "Elsewhere";
        pass(900);
        assertNull(ben.together.leader());
        assertTrue(anna.together.listeners().isEmpty());
        assertEquals(List.of("Anna is not in your channel any more."), ben.told);
        ben.channel = "Elsewhere"; // asks who shares there
        pass(900);
        assertTrue(ben.together.hosts().containsKey("Anna"));
    }

    @Test
    void endsWhenSharingEndsOrTheOtherOneDisappears() {
        listening();
        anna.together.share(false);
        assertNull(ben.together.leader());
        assertTrue(ben.together.hosts().isEmpty());
        listening();
        users.remove("Anna");
        new User("Anna"); // same name, but silent
        pass(90_000);
        assertNull(ben.together.leader());
    }

    @Test
    void whoFollowsDoesNotShare() {
        listening();
        ben.together.share(true);
        pass(40_000);
        assertTrue(anna.together.hosts().isEmpty());
        ben.together.stopListening();
        pass(3000);
        assertTrue(anna.together.hosts().containsKey("Ben"));
    }

    @Test
    void songsWithoutAnAlbumAreShownButNotStarted() {
        anna.hear(LOCAL, true, 0);
        anna.together.share(true);
        pass(6000);
        assertTrue(ben.together.hosts().containsKey("Anna"));
        ben.together.listenTo("Anna");
        assertNull(ben.together.leader());
        assertEquals(List.of(), ben.did);
        assertEquals(1, ben.told.size());
    }

    @Test
    void nonsenseFromStrangersIsIgnored() {
        String good = Message.of(new Playback(ONE, true, 5, clock), clock);
        assertTrue(Message.read(good, clock).isPresent());
        for (String bad : List.of("", "1", "2\tASK", "1\tHELLO", "1\tASK\tmore", good.replace(ONE.albumId(), "x & calc.exe"), good.replace("\t3\t", "\t-3\t"),
                good.replace("180000", "99999999999999999999"), good.replace("One", ""), good + "\tx")) {
            assertTrue(Message.read(bad, clock).isEmpty(), bad);
        }
        Song long_ = Message.read(good.replace("One", "O".repeat(5000) + "\n"), clock).orElseThrow().playback().song();
        assertEquals(200, long_.title().length());
    }
}
