package com.github.ozanaaslan.ts3jbridge.noise;

import com.github.ozanaaslan.ts3jbridge.api.event.Subscription;
import com.github.ozanaaslan.ts3jbridge.api.module.Module;
import com.github.ozanaaslan.ts3jbridge.api.settings.Setting;
import com.github.ozanaaslan.ts3jbridge.api.ui.UiAction;

/** Takes keyboard, fan and hiss out of your microphone. Works as soon as it is enabled. */
public final class NoiseCancellingModule extends Module {

    private static final String GENTLE = "Gentle";
    private static final String BALANCED = "Balanced";
    private static final String STRONG = "Strong";

    private volatile EngineChoice engine;
    private volatile boolean active;
    private volatile double remaining;
    private Subscription others;

    @Override
    public void onEnable() {

        Setting<Boolean> on = settings().check("on", "Noise cancelling", true)
                .help("Also in the menu of the microphone button in the toolbar, and as a hotkey");
        Setting<String> engineName = settings().choice("engine", "Engine", EngineChoice.RNNOISE.label,
                        EngineChoice.RNNOISE.label, EngineChoice.DEEP_FILTER_NET.label)
                .help("RNNoise is light and quick. DeepFilterNet cleans more thoroughly, but needs about twice the processor time and 10 ms more delay");
        Setting<String> strength = settings().choice("strength", "Strength", BALANCED, GENTLE, BALANCED, STRONG)
                .help("Gentle leaves a little of the room, Strong removes all it can");
        Setting<Boolean> forOthers = settings().check("others", "Also clean up the voices of others", false)
                .help("Only you hear the difference. Needs more processor time the more people talk");

        useEngine(engineName.get());
        engineName.onChange(this::useEngine);
        active = on.get();
        remaining = remaining(strength.get());
        strength.onChange(s -> remaining = remaining(s));

        audio().microphone(cleaner());
        cleanOthers(forOthers.get());
        forOthers.onChange(this::cleanOthers);

        UiAction tick = ui().microphoneMenu().addCheck("Noise cancelling", active, on::set);
        on.onChange(value -> {
            active = value;
            tick.setChecked(value);
        });
        hooks().hotkey("toggle", "Noise cancelling on/off", () -> on.set(!on.get()));
        logger().info("Noise cancelling is {}, strength {}, for others {}", active ? "on" : "off", strength.get(), forOthers.get() ? "too" : "not");
    }

    private Cleaner cleaner() {
        return new Cleaner(() -> engine, () -> active, () -> remaining);
    }

    private void useEngine(String name) {
        long start = System.nanoTime();
        EngineChoice wanted = EngineChoice.of(name);
        wanted.load(); // now, not on the audio thread
        engine = wanted;
        logger().info("Cleaning with {}, loaded in {} ms", wanted.label, (System.nanoTime() - start) / 1_000_000);
    }

    private synchronized void cleanOthers(boolean wanted) {
        if (wanted == (others != null)) {
            return;
        }
        if (wanted) {
            others = audio().voices(this::cleaner);
        } else {
            others.unsubscribe();
            others = null;
        }
    }

    /** How much of the noise stays: a quarter, a sixteenth (24 dB less), nothing. */
    private static double remaining(String strength) {
        return switch (strength) {
            case GENTLE -> 0.25;
            case STRONG -> 0;
            default -> 0.0625;
        };
    }
}
