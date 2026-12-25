# Development

This project holds only modules and the Shadow server. The plugin itself, its SDK, the guide and the JavaScript engine are the
project **ts3jbridge**; how modules are written is described there.

## Layout

| Folder | What it is |
|---|---|
| `ts3jbridge-direct/` | Module "Direct connections": connects people of a channel directly with iroh, for other modules (`DirectModule.circle`). Asks before every new person, because a direct connection shows the IP address; the first contact goes through TeamSpeak without an address in it. |
| `ts3jbridge-files/` | Module "Send Files": sends files to one person over the module "Direct connections" (`DirectModule.expect` and `connect`), after they accepted. `Transfers` does all of it and knows neither TeamSpeak nor the network, so other modules can use it with their own way of talking. |
| `ts3jbridge-chat/` | Module "Reworked Chat": a page over the chat of TeamSpeak (`Ui.chat`), for people who both have it. Private messages and files go over the module "Direct connections" with an encryption of its own (`Safe`: X25519, Ed25519, AES-GCM; `Keys` remembers who has which key). The page in `src/main/resources/page` must run in Chromium 83. |
| `ts3jbridge-shadow/` | Module "Shadow": private calls and Shadow servers in a tab of their own (`Ui.serverPage`). `Calls` rings and connects, `Room` is a call or a server that one sees, `Remote` is the connection to a server, `Voice`, `Jitter` and `Opus` are the sound, `ChannelKey` encrypts channels with a password. Other modules get into it through `ShadowSession`. Built on the module "Direct connections". |
| `ts3jbridge-shadow-server/` | The server for it, with Spring Boot, a database and a web panel; no module. See its [README](ts3jbridge-shadow-server/README.md). `Hub` decides everything, `State` is what is kept, `Lines` and `Udp` carry the sound, `Panel` and `Rules` are the web panel and its automations. |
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

The SDK is in no public Maven repository. Put the project ts3jbridge next to this folder and run once in it:

```
mvn install -pl ts3jbridge-sdk -am -DskipTests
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
`tools/dev.ps1`, which also builds the SDK and works in a terminal, for example `tools\dev.ps1 modules video,direct`. A new module
needs a copy of one of the files in `.run/` with its name.
