# Development

This project holds only modules. The plugin itself, its SDK, the guide and the JavaScript engine are the
project **ts3jbridge**; how modules are written is described there.

## Layout

| Folder | What it is |
|---|---|
| `ts3jbridge-direct/` | Module "Direct connections": connects people of a channel directly with iroh, for other modules (`DirectModule.circle`), and leads to servers that are behind a tunnel (`Tunnel`). Asks before every new person, because a direct connection shows the IP address; the first contact goes through TeamSpeak without an address in it. |
| `ts3jbridge-files/` | Module "Send Files": sends files to one person over the module "Direct connections" (`DirectModule.expect` and `connect`), after they accepted. `Transfers` does all of it and knows neither TeamSpeak nor the network, so other modules can use it with their own way of talking. |
| `ts3jbridge-chat/` | Module "Reworked Chat": a page over the chat of TeamSpeak (`Ui.chat`), for people who both have it. Private messages and files go over the module "Direct connections" with an encryption of its own (`Safe`: X25519, Ed25519, AES-GCM; `Keys` remembers who has which key). The page in `src/main/resources/page` must run in Chromium 83. |
| `ts3jbridge-video/` | Module "Video": shares a screen, a window or a camera, with the sound of the computer, over the module "Direct connections". FFmpeg (LGPL 3, from JavaCPP) records, encodes and decodes in processes of its own; `native/{win,linux}/screenhelper.cpp` lists windows and records sound, `castscreen.cpp` next to it records on Wayland (the portal asks the user, PipeWire brings the pictures), so build with CMake before Maven. Linux needs `libx11-dev libpulse-dev libdbus-1-dev libpipewire-0.3-dev` for that. Windows and Linux. |
| `ts3jbridge-whiteboard/` | Module "Whiteboard": Excalidraw for each channel in a dock (`Ui.webDock`), shared over the module "Direct connections". The page in `src/main/resources/page` must run in Chromium 83, the browser of the client. |
| `ts3jbridge-soundboard/` | Module "Soundboard": buttons that play MP3 and WAV files into the microphone, with a hotkey for each; takes over the sounds of RP Soundboard. Contains the MP3 decoder of JLayer (LGPL). |
| `ts3jbridge-noise-cancelling/` | Module that removes noise from the microphone: Java versions of RNNoise 0.2 (BSD) and DeepFilterNet 3 (MIT; weights made with `tools/ExportDeepFilterNet.java`), licences in its jar, behind the module API. |
| `ts3jbridge-spotify/` | Module "Listen Together": people in a channel hear the same song in their own Spotify. Reads and operates the Spotify app through `spotify.ps1` (Windows media controls and accessibility interface) or `native/linux/spotifyhelper.cpp` (Linux, D-Bus interface for media players), no Spotify API; the modules talk through `peers()`. Spotify tells the address of the album on Windows and that of the song on Linux, so people with Windows cannot follow somebody with Linux. |
| `ts3jbridge-subtitles/` | Module "Subtitles": shows what people say next to their names, with the engine Vosk or Whisper (both offline; contains their libraries, see `licenses/NOTICE.txt`). The speech models are not in the repository: put `vosk-model-small-de-0.15/`, `vosk-model-small-en-us-0.15/` (alphacephei.com/vosk/models) and `ggml-base-q5_1.bin` (huggingface.co/ggerganov/whisper.cpp) into `config/subtitles/models`. |
| `native/` | Small C++ programs for Video and Listen Together, for Windows and Linux |
| `tools/dev.ps1` | Builds, tests and installs with one command |

Windows take their colours and buttons from `Look` of the SDK; a module can extend it with shapes of its own.

The packages are `com.github.ozanaaslan.ts3jbridge.<module>`. A module sees only `...api.*` of the plugin, and the modules that its
`module.json` names under `depends` or `softDepends`.

## Building

Requirements: a JDK 25 (`JAVA_HOME`), CMake 3.20+, a C++17 compiler, Maven 3.9+. Linux needs
`libx11-dev libpulse-dev libdbus-1-dev libpipewire-0.3-dev` for Video and Listen Together.

The SDK is in no public Maven repository, and neither is the module Shadow, which Chat, Video, Whiteboard and Soundboard are compiled
against (Shadow itself needs Direct connections and Send Files from here). Put the projects ts3jbridge and ts3jbridge-shadow next to this
folder and run once, in this order:

```
mvn -f ../ts3jbridge/pom.xml install -pl ts3jbridge-sdk -am -DskipTests
mvn install -pl ts3jbridge-direct,ts3jbridge-files -am -DskipTests
mvn -f ../ts3jbridge-shadow/pom.xml install -pl plugin -am -DskipTests
```

Then here, first the native programs, because Maven packs them into the jars:

```
cmake -S . -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build --config Release
mvn package
```

Every module is one file, `ts3jbridge-<module>/target/<module>.jar`.

**With one click (CLion on Windows):** the run configurations in `.run/` build modules and copy them into TeamSpeak: "Install all
modules", and one for each under "ts3jbridge single modules". Those under "ts3jbridge build only" copy nothing; "Build and test
everything" also runs all tests. TeamSpeak must be closed and ts3jbridge installed, otherwise they stop and say so. All of them use
`tools/dev.ps1`, which also does that and works in a terminal, for example `tools\dev.ps1 modules video,direct`. A new module
needs a copy of one of the files in `.run/` with its name.

## Release

A push to `main` with changed code builds and tests everything on GitHub, signs the modules and publishes the next version, 0.1.2 after
0.1.1, with every jar. Modules that did not change stay as they were, so people only get updates that are some. For a number of your own,
such as 0.2.0, use the run configuration "Publish new version" or push a tag `v0.2.0`. **Check for updates** in the
Module Manager looks at the newest published release, because `"updates"` in each `module.json` names this repository. The small files
beside the jars (`chat.json`) tell it the version and the checksum, so it does not have to fetch the jars for that.

The run configurations under "ts3jbridge release" do the rest without GitHub: "Sign built modules" (asks for the password of your key),
"Pack zip for friends" (from the published releases) and "Clean up build files". All of them use `tools/release.ps1`.

It needs a key, once. Without it there is no release, because modules that are not signed can never be updated:

1. `java ../ts3jbridge/tools/Release.java --new-key` makes `.ts3jbridge/author.p12` in your home folder. Keep a copy of the file and the password.
2. Under **Settings → Secrets and variables → Actions** of this repository, and of ts3jbridge-shadow, add `MODULE_KEY_PASSWORD` (the
   password) and `MODULE_KEY`, the file as text. In PowerShell this puts it into the clipboard:
   `[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\.ts3jbridge\author.p12")) | Set-Clipboard`

`tools/pack-release.sh` does the signing and packing and also runs without GitHub.
