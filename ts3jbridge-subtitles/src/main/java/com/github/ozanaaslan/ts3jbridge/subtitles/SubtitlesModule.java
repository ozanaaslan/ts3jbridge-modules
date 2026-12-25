package com.github.ozanaaslan.ts3jbridge.subtitles;

import com.github.ozanaaslan.ts3jbridge.api.client.Client;
import com.github.ozanaaslan.ts3jbridge.api.client.Server;
import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.ui.MenuRef;
import com.github.ozanaaslan.ts3jbridge.api.ui.UiAction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/** Live subtitles: what people say appears next to their names. */
public final class SubtitlesModule extends Module {

    private Captions<Client> captions;
    private Setting<String> engine;
    private Setting<String> language;
    private Setting<Boolean> mine;
    private final List<Subscription> listening = new ArrayList<>();
    private Speech<Client> speech;
    private volatile Client me;

    @Override
    public void onEnable() throws Exception {
        captions = new Captions<>(client -> ui().bubble(client));

        Setting<Boolean> on = settings().check("on", "Subtitles", true)
                .help("Also in the menu of the speaker button in the toolbar, and as a hotkey");
        engine = settings().choice("engine", "Engine", EngineChoice.VOSK.label, EngineChoice.VOSK.label, EngineChoice.WHISPER.label)
                .help("Vosk follows word by word and needs little processor time. Whisper understands more and writes punctuation, "
                        + "but is a second or two later and needs much more processor time");
        language = settings().choice("language", "Language", EngineChoice.Language.usual().label,
                        EngineChoice.Language.GERMAN.label, EngineChoice.Language.ENGLISH.label)
                .help("What people speak");
        mine = settings().check("mine", "Also show what you say", false)
                .help("Next to your own name. Only you see it; good for trying things out");
        Files.createDirectories(models());

        engine.onChange(value -> change());
        language.onChange(value -> change());
        mine.onChange(value -> restart(on.get()));

        MenuRef menu = ui().speakerMenu();
        menu.addSeparator();
        UiAction tick = menu.addCheck("Subtitles", on.get(), on::set);
        on.onChange(value -> {
            tick.setChecked(value);
            restart(value);
        });
        hooks().hotkey("toggle", "Subtitles on/off", () -> on.set(!on.get()));

        timers().every(0.25, captions::tidy);
        timers().every(1, () -> me = teamSpeak().servers().current().filter(Server::isConnected).map(Server::self).orElse(null));
        restart(on.get());
    }

    @Override
    public void onDisable() {
        restart(false);
    }

    /**
     * For other modules: recognizes recorded speech in the language of the settings, independently of the subtitles.
     * Takes Whisper if its model is there, because it is more exact and nobody waits for every word.
     */
    public Transcriber transcriber() throws java.io.IOException {
        EngineChoice.Language spoken = EngineChoice.Language.of(language.get());
        EngineChoice best = Files.exists(EngineChoice.WHISPER.model(models(), spoken)) ? EngineChoice.WHISPER : EngineChoice.VOSK;
        logger().info("Transcribing for another module with {} in {}", best.label, spoken.label);
        return new Transcriber(best.load(models(), spoken));
    }

    private Path models() {
        return dataFolder().resolve("models");
    }

    private Callable<Engine> chosen() {
        EngineChoice choice = EngineChoice.of(engine.get());
        EngineChoice.Language spoken = EngineChoice.Language.of(language.get());
        return () -> choice.load(models(), spoken);
    }

    private synchronized void change() {
        if (speech != null) {
            speech.use(chosen());
        }
    }

    private synchronized void restart(boolean on) {
        listening.forEach(Subscription::unsubscribe);
        listening.clear();
        logger().info("Subtitles {}{}", on ? "on: " + engine.get() + ", " + language.get() : "off", on && mine.get() ? ", also for me" : "");
        if (!on) {
            if (speech != null) {
                speech.stop();
                speech = null;
            }
            captions.clear();
            return;
        }
        if (speech == null) {
            speech = new Speech<>(chosen(), captions, logger());
        }
        Speech<Client> to = speech;
        listening.add(audio().listen(to::hear));
        if (mine.get()) {
            listening.add(audio().microphone(block -> {
                Client self = me;
                if (self != null) {
                    to.hear(self, block);
                }
            }));
        }
    }
}
