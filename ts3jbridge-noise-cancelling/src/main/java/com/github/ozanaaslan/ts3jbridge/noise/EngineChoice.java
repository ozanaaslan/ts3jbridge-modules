package com.github.ozanaaslan.ts3jbridge.noise;

import java.util.function.Supplier;

/** The engines the user can choose from. */
enum EngineChoice implements Supplier<Engine> {
    RNNOISE("RNNoise") {
        @Override
        void load() {
            Network.shared();
        }

        @Override
        public Engine get() {
            return new RnNoise();
        }
    },
    DEEP_FILTER_NET("DeepFilterNet") {
        @Override
        void load() {
            DeepFilterNetwork.shared();
        }

        @Override
        public Engine get() {
            return new DeepFilterNet();
        }
    };

    final String label;

    EngineChoice(String label) {
        this.label = label;
    }

    /** Reads the weights. Takes a moment, so not on the audio thread. */
    abstract void load();

    static EngineChoice of(String label) {
        for (EngineChoice c : values()) {
            if (c.label.equals(label)) {
                return c;
            }
        }
        return RNNOISE;
    }
}
