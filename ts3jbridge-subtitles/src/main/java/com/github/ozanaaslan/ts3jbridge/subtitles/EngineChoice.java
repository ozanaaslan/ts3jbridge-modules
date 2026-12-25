package com.github.ozanaaslan.ts3jbridge.subtitles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The engines the user can choose from. */
enum EngineChoice {
    VOSK("Vosk") {
        @Override
        Path model(Path models, Language language) {
            return models.resolve(language == Language.ENGLISH ? "vosk-model-small-en-us-0.15" : "vosk-model-small-de-0.15");
        }

        @Override
        Engine open(Path model, Language language) throws IOException {
            return new Vosk(model);
        }
    },
    WHISPER("Whisper") {
        @Override
        Path model(Path models, Language language) {
            return models.resolve("ggml-base-q5_1.bin");
        }

        @Override
        Engine open(Path model, Language language) throws IOException {
            return new Whisper(model, language);
        }
    };

    enum Language {
        GERMAN("German", "de"), ENGLISH("English", "en");

        final String label;
        final String code;

        Language(String label, String code) {
            this.label = label;
            this.code = code;
        }

        static Language of(String label) {
            return ENGLISH.label.equals(label) ? ENGLISH : GERMAN;
        }

        /** The language of the user's system, if we have it. */
        static Language usual() {
            return java.util.Locale.getDefault().getLanguage().equals("de") ? GERMAN : ENGLISH;
        }
    }

    final String label;

    EngineChoice(String label) {
        this.label = label;
    }

    abstract Path model(Path models, Language language);

    abstract Engine open(Path model, Language language) throws IOException;

    Engine load(Path models, Language language) throws IOException {
        Path model = model(models, language);
        if (!Files.exists(model)) {
            throw new IOException("the speech model " + model.getFileName() + " is missing in " + models);
        }
        return open(model, language);
    }

    static EngineChoice of(String label) {
        return WHISPER.label.equals(label) ? WHISPER : VOSK;
    }
}
