# ts3jbridge modules

Modules for [ts3jbridge](https://github.com/ozanaaslan/ts3jbridge), the plugin that runs Java and JavaScript in the
**TeamSpeak 3 client**.

> A community project. It is not made, supported or endorsed by TeamSpeak Systems GmbH.

| Module | What it does | Needs |
|---|---|---|
| **Reworked Chat** | A modern chat with pictures, GIFs, code and files for people who both have it; private messages encrypted from computer to computer | Direct connections |
| **Video** | Shares a screen, a window or a camera, with the sound of the computer. Windows and Linux | Direct connections |
| **Whiteboard** | Excalidraw for each channel, drawn on together | Direct connections |
| **Send Files** | Sends files straight to one person, without the server | Direct connections |
| **Direct connections** | Connects people with each other for the modules above, after asking | |
| **Soundboard** | Plays MP3 and WAV files into the channel, with hotkeys | |
| **Noise Cancelling** | Takes keyboard, fan and hiss out of the microphone | |
| **Listen Together** | The same song in everybody's own Spotify. Windows and Linux | |
| **Subtitles** | Shows what people say next to their names, offline | speech models |

**Shadow**, private calls and servers of your own inside TeamSpeak, is a project of its own: [ts3jbridge-shadow](https://github.com/ozanaaslan/ts3jbridge-shadow). Reworked Chat,
Video, Whiteboard and Soundboard also work there.

## Install

1. Install [ts3jbridge](https://github.com/ozanaaslan/ts3jbridge).
2. Download the modules under [Releases](https://github.com/ozanaaslan/ts3jbridge-modules/releases), as soon as there is one, or build them: [DEVELOPMENT.md](DEVELOPMENT.md).
3. Drop the `.jar` files onto **Plugins → ts3jbridge → Module Manager…**

Tried on Windows and in TeamSpeak 3.6.2 on Ubuntu 24.04; most of what happens between people has only been tried with made-up people
on one computer. Not tried on macOS.

## Good to know

Modules that connect people directly ask first, because each side can then see the other's IP address.

**Reworked Chat.** The modern view appears as soon as somebody else has the module too; **Classic view** below the chat brings the usual
one back. Once both agreed to **Chat directly and encrypted**, private messages and files no longer touch the server, and with
**Verify** both compare a number to be sure that nobody is in between. In a channel the text still goes through the server, so that
everybody can read it. Pictures and sounds of people you trust appear at once, everything else after a click.

**Send Files.** Right-click somebody and choose **Send files...** Both can pause, and a transfer goes on where it was after a lost
connection or a restart. At the end the file is compared with the original.

**Video.** Symbols behind the names show who shares and who watches; only those who may watch are told.

**TeamSpeak from Flathub.** To share a screen, pick **Choose a screen or window**; the windows below it are only those of X11
programs. To listen along with Spotify, allow it once:
`flatpak override --user --talk-name=org.mpris.MediaPlayer2.spotify com.teamspeak.TeamSpeak3`

## Licence

[GNU General Public License](LICENSE), version 3 or later, with a [permission to combine it with TeamSpeak](LICENSE-EXCEPTION.md).
Software from others in the modules is listed in [THIRD-PARTY.md](THIRD-PARTY.md). TeamSpeak is a trademark of its owner.
