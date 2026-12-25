package com.github.ozanaaslan.ts3jbridge.soundboard;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioBlock;
import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowEvent;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowModule;
import com.github.ozanaaslan.ts3jbridge.shadow.ShadowSession;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Shadow calls and servers, and the sounds that a server has for everybody. A class of its own, because that module may be missing. */
final class ShadowSounds {

    private final SoundboardModule module;
    private final ShadowModule shadow;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final Map<String, Wave> waves = new ConcurrentHashMap<>();

    ShadowSounds(SoundboardModule module) {
        this.module = module;
        shadow = module.context().modules().instance("shadow", ShadowModule.class).orElseThrow();
        subscriptions.add(module.events().subscribe(ShadowEvent.Sounds.class, e -> module.refresh()));
        subscriptions.add(module.events().subscribe(ShadowEvent.Connected.class, e -> module.refresh()));
        subscriptions.add(module.events().subscribe(ShadowEvent.Disconnected.class, e -> module.refresh()));
    }

    void close() {
        subscriptions.forEach(Subscription::unsubscribe);
    }

    /** Where the microphone of the user is: a call goes before a server. */
    private Optional<ShadowSession> here() {
        List<ShadowSession> all = shadow.sessions().stream().filter(ShadowSession::isConnected).toList();
        return all.stream().filter(s -> !s.isServer()).findFirst().or(() -> all.stream().findFirst());
    }

    private Optional<ShadowSession> server() {
        return shadow.sessions().stream().filter(s -> s.isServer() && s.isConnected() && s.longestSound() > 0).findFirst();
    }

    boolean isHere() {
        return here().isPresent();
    }

    boolean isMuted() {
        return here().flatMap(ShadowSession::self).map(ShadowSession.Person::muted).orElse(false);
    }

    /** @param others below 0 for not to them; the same for the user */
    List<ShadowSession.Playing> play(AudioClip clip, double others, double me) {
        short[] sound = new short[clip.frames()];
        for (int i = 0; i < sound.length; i++) {
            sound[i] = AudioBlock.clip(clip.sample(i, 0, 1));
        }
        List<ShadowSession.Playing> all = new ArrayList<>();
        here().ifPresent(s -> {
            if (me > 0) {
                s.listen(sound, me).ifPresent(all::add);
            }
            if (others > 0) {
                s.speak(sound, others).ifPresent(all::add);
            }
        });
        return all;
    }

    /** The name of the server with a soundboard, or empty. */
    String name() {
        return server().map(ShadowSession::name).orElse("");
    }

    boolean mayEdit() {
        return server().filter(s -> s.may("sounds.edit")).isPresent();
    }

    List<BoardSound> sounds() {
        return server().map(s -> s.sounds().stream().map(x -> new BoardSound(x.id(), "", x.name(), 100, 0, 0)).toList()).orElse(List.of());
    }

    Wave wave(String id) {
        return waves.get(id);
    }

    /** Gets the sounds that are not known yet, to show what they look like. Not on the thread of a window. */
    void measure() throws Exception {
        ShadowSession s = server().orElse(null);
        if (s != null) {
            waves.keySet().retainAll(s.sounds().stream().map(ShadowSession.Sound::id).toList());
            for (ShadowSession.Sound x : s.sounds()) {
                if (!waves.containsKey(x.id())) {
                    waves.put(x.id(), Wave.of(clip(s.sound(x.id()).get(20, TimeUnit.SECONDS))));
                    module.refresh();
                }
            }
        }
    }

    private static AudioClip clip(short[] mono) {
        short[] stereo = new short[mono.length * 2];
        for (int i = 0; i < mono.length; i++) {
            stereo[2 * i] = stereo[2 * i + 1] = mono[i];
        }
        return new AudioClip(stereo);
    }

    void play(String id) {
        server().ifPresent(s -> s.playSound(id));
    }

    void stop() {
        server().ifPresent(ShadowSession::stopSound);
    }

    double seconds(String id) {
        return server().stream().flatMap(s -> s.sounds().stream()).filter(x -> x.id().equals(id)).mapToDouble(ShadowSession.Sound::seconds).findFirst().orElse(0);
    }

    /** Waits until it is there. */
    void add(String name, AudioClip clip) throws Exception {
        ShadowSession s = server().orElseThrow(() -> new java.io.IOException("You are not on a Shadow server with a soundboard"));
        if (clip.seconds() > s.longestSound() + 0.05) {
            throw new java.io.IOException("\"" + name + "\" is too long: this server takes up to " + s.longestSound() + " seconds. Cut it first");
        }
        short[] sound = new short[Math.min(clip.frames(), s.longestSound() * AudioBlock.SAMPLE_RATE)];
        for (int i = 0; i < sound.length; i++) {
            sound[i] = AudioBlock.clip(clip.sample(i, 0, 1));
        }
        try {
            s.addSound(name, sound).get(60, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable why = e.getCause() instanceof java.util.concurrent.CompletionException c ? c.getCause() : e.getCause();
            throw new java.io.IOException(String.valueOf(why.getMessage()));
        }
    }

    void rename(String id, String name) {
        server().ifPresent(s -> s.renameSound(id, name));
    }

    void remove(String id) {
        server().ifPresent(s -> s.removeSound(id));
    }
}
