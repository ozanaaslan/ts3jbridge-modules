package com.github.ozanaaslan.ts3jbridge.spotify;

import com.github.ozanaaslan.ts3jbridge.api.client.Audience;
import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.widget.Element;
import com.github.ozanaaslan.ts3jbridge.api.widget.Widget;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;


/**
 * Hearing Spotify together with others in the channel. Everybody uses their own Spotify; the modules only
 * tell each other what is playing and where. Nothing is shared before the user ticks it.
 */
public final class SpotifyModule extends Module implements Together.World<Client>, Player.Listener {


    private final Together<Client> together = new Together<>(this);
    private Setting<Boolean> share;
    private Audience audience;
    private Widget widget;
    private Player player;
    private boolean broken;
    private volatile Server home;

    @Override
    public void onEnable() {
        if (!HelperPlayer.WINDOWS && !HelperPlayer.LINUX) {
            widgets().add("spotify", "Listen together", server -> Element.small("Works only on Windows and Linux so far"));
            return;
        }
        audience = new Audience(teamSpeak().contacts(), store());
        share = settings().check("share", "Share what I hear on Spotify", false)
                .help("People in your channel who have this module see your current song and can listen along in their own Spotify");
        share.onChange(this::share);
        peers().onMessage((from, text) -> {
            together.message(from, text);
            widget.update();
        });
        hooks().clientMenu("Listen along on Spotify", this::listenTo);
        hooks().clientMenu("Leave out of my music, or let in again", c -> leaveOut(c, !audience.isLeftOut(c.uniqueId())));
        widget = widgets().add("spotify", "Listen together", server -> draw()).updateEvery(1);
        timers().every(0.5, this::tick);
        share(share.get());
    }

    @Override
    public void onDisable() {
        together.close();
        closePlayer();
    }

    private void share(boolean on) {
        home = null;
        together.share(on);
        tick();
        widget.update();
    }

    private void listenTo(Client person) {
        if (!together.hosts().containsKey(person)) {
            tell(name(person) + " does not share any music here.");
            return;
        }
        home = person.server();
        logger().info("Listening along with {}", name(person));
        together.listenTo(person);
        widget.update();
    }

    private void leaveOut(Client person, boolean out) {
        audience.leaveOut(person.uniqueId(), out);
        logger().info("{} {}", name(person), out ? "is left out" : "is let in again");
        together.audienceChanged(person);
        tell(name(person) + (out ? " cannot see or follow your music any more." : audience.allows(person.uniqueId()) ? " can see and follow your music again."
                : " is not left out any more, but blocked or not a friend."));
        widget.update();
    }

    private void onlyFriends(boolean only) {
        audience.setOnlyFriends(only);
        here().forEach(together::audienceChanged);
        widget.update();
    }

    private void tick() {
        if (together.needsPlayer()) {
            player();
        } else {
            closePlayer();
        }
        together.tick();
    }

    // ---- display

    private Element draw() {
        List<Element> lines = new ArrayList<>();
        Client leader = together.leader();
        Map<Client, Playback> hosts = together.hosts();
        if (leader != null && hosts.containsKey(leader)) {
            lines.add(Element.bold("With " + name(leader)));
            lines.add(Element.text(hosts.get(leader).song().label()));
            lines.add(bar(hosts.get(leader)));
            lines.add(Element.button("Stop listening along", () -> {
                logger().info("Stopped listening along");
                together.stopListening();
                widget.update();
            }));
            hosts.remove(leader);
        } else {
            lines.add(Element.check("Share what I hear", share.get(), share::set));
            Playback mine = together.mine();
            if (share.get()) {
                lines.add(Element.small(broken ? "Spotify cannot be read, see the log" : mine == null ? "Spotify is not playing anything" : mine.song().label()));
                lines.add(Element.check("Only with my friends", audience.isOnlyFriends(), this::onlyFriends));
                for (Client listener : together.listeners()) {
                    lines.add(Element.small(name(listener) + " listens along"));
                    lines.add(Element.button("Leave out", () -> leaveOut(listener, true)));
                }
            }
        }
        hosts.forEach((person, playback) -> {
            lines.add(Element.line());
            lines.add(Element.bold(name(person)));
            lines.add(Element.text(playback.song().label()));
            lines.add(bar(playback));
            lines.add(Element.button("Listen along", () -> listenTo(person)));
        });
        return Element.column(lines.toArray(Element[]::new));
    }

    private Element bar(Playback p) {
        long at = p.positionAt(now());
        long length = p.song().lengthMs();
        return Element.bar((p.playing() ? "" : "Paused, ") + minutes(at) + " / " + minutes(length), length == 0 ? 0 : (double) at / length);
    }

    private static String minutes(long ms) {
        return ms / 60000 + ":" + String.format("%02d", ms / 1000 % 60);
    }

    // ---- my Spotify

    @Override
    public synchronized Player player() {
        if (player == null && !broken) {
            try {
                player = new HelperPlayer(dataFolder(), this, logger());
                logger().info("Started the helper for Spotify");
            } catch (IOException e) {
                broken = true;
                logger().error("Could not start the helper for Spotify", e);
            }
        }
        return player;
    }

    private void closePlayer() {
        Player old;
        synchronized (this) {
            old = player;
            player = null;
            broken = false;
        }
        if (old != null) {
            old.close();
            logger().info("Ended the helper for Spotify, nobody needs it");
            together.playback(null);
        }
    }

    @Override
    public void playback(Playback now) {
        together.playback(now);
    }

    @Override
    public void started(String problem) {
        if (problem == null || problem.equals("newer")) {
            logger().debug("Starting a song: {}", problem == null ? "ok" : "a newer one came first");
        } else {
            logger().warn("Spotify did not start the song: {}", problem);
        }
        together.started(problem);
    }

    // ---- my TeamSpeak

    /** The server this happens on; it stays the same while I look at another tab. */
    private Server home() {
        Server h = home;
        if (h == null || !h.isConnected()) {
            h = teamSpeak().servers().current().filter(Server::isConnected).orElse(null);
            home = h;
        }
        return h;
    }

    @Override
    public long now() {
        return System.currentTimeMillis();
    }

    @Override
    public Object place() {
        Server h = home();
        return h == null ? null : h.currentChannel();
    }

    @Override
    public void sendToChannel(String text) {
        Server h = home();
        if (h != null) {
            peers().sendToChannel(h, text).onError(e -> logger().debug("Not sent to the channel: {}", e.getMessage()));
        }
    }

    @Override
    public void sendTo(Client person, String text) {
        peers().sendTo(person, text).onError(e -> logger().debug("Not sent to one person: {}", e.getMessage()));
    }

    @Override
    public List<Client> here() {
        try {
            Server h = home();
            return h == null ? List.of() : h.currentChannel().clients().stream().filter(c -> !c.equals(h.self())).toList();
        } catch (RuntimeException justLeft) {
            return List.of();
        }
    }

    @Override
    public boolean allows(Client person) {
        try {
            return audience.allows(person.uniqueId());
        } catch (RuntimeException justLeft) {
            return false;
        }
    }

    @Override
    public boolean blocks(Client person) {
        try {
            return teamSpeak().contacts().isBlocked(person);
        } catch (RuntimeException justLeft) {
            return true;
        }
    }

    @Override
    public boolean isHere(Client person) {
        try {
            return person.server().isConnected() && person.exists() && person.channel().equals(person.server().currentChannel());
        } catch (RuntimeException justLeft) {
            return false;
        }
    }

    @Override
    public boolean canStart(Song song) {
        return HelperPlayer.LINUX ? song.canBeStarted() : song.hasAlbum();
    }

    @Override
    public String name(Client person) {
        try {
            return person.nickname();
        } catch (RuntimeException justLeft) {
            return "Somebody";
        }
    }

    @Override
    public void tell(String text) {
        show(text.replace("[", "\\[")); // names and titles come from strangers: no links or colours
    }
}
