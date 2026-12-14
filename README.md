# boox-reader

Review Claude Code's documents on a Boox e-ink tablet with a pen and your voice.

A Claude Code session opens a markdown doc on the tablet. You write in the margin or hold to record a voice note on a passage. Each comment is delivered back into that session as a prompt; Claude's reply appears as a card next to the passage. Tap **Update document** and Claude edits the source, pushes a new version, and the tablet redlines what changed.

<!-- TODO: screenshots: library, a page with margin ink and reply cards, a redlined update -->

```
tablet (Android app) ──USB or iroh──▶ hub (reader serve) ──▶ Claude Code session
                     ◀── reply / push ──                   ◀── reader reply / push
```

| Path | Contents |
|---|---|
| `android/` | Kotlin app: paged markdown, Onyx raw pen ink, hold-to-talk voice notes, margin threads, redlines, charts |
| `rust/reader` | `reader`: the hub (`reader serve`) and the CLI Claude calls |
| `rust/reader-core`, `rust/reader-android` | iroh transport shared by the hub and the tablet (JNI library) |
| `skill/` | The `/reader` Claude Code skill and `WRITING.md`, the guide to writing docs that read well on e-ink |
| `samples/` | `showcase.md` uses every block type the tablet renders |
| `scripts/` | Builds (local or remote) and hub contract tests |

## Requirements

| For | Needs |
|---|---|
| Tablet | A Boox device supported by the Onyx pen SDK (developed on a Note Air 6C), Android 9 or later, USB debugging on |
| Hub | macOS (Linux untested), Rust 1.85 or later, `adb`, `ffmpeg`, `rsvg-convert` (librsvg) for SVG images |
| Voice transcription | Handy at `/Applications/Handy.app` (macOS), or any command set in `READER_TRANSCRIBE` (see below); without one, voice notes arrive as "(transcription failed)" |
| Delivery into Claude | herdr by default, or any command set in `READER_DELIVER` (tmux example below); without one, comments queue in the hub |
| Android build | JDK 17, Android SDK platform 35, build-tools 35.0.0, NDK 27.2.12479018, `cargo-ndk` and the `aarch64-linux-android` Rust target (Gradle comes from the wrapper) |

## Build

### Hub and CLI

```sh
make hub-build          # rust/ -> skill/bin/reader
ln -s "$PWD/skill" ~/.claude/skills/reader
```

### Android app, locally

```sh
export ANDROID_HOME=~/Library/Android/sdk     # or wherever your SDK lives
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018"
cargo install cargo-ndk && rustup target add aarch64-linux-android
make install            # tunnel .so, APK into out/reader.apk, adb install, launch
```

The first build creates `android/debug.keystore`. It is git-ignored; back it up, since an APK signed with a different key only installs after uninstalling, which wipes the app's data.

The Onyx SDK is served from `repo.boox.com` over plain HTTP (its HTTPS endpoint fails the TLS handshake). Gradle checks every dependency, the Onyx artifacts included, against the sha256 values in `android/gradle/verification-metadata.xml`, and the wrapper pins the Gradle distribution's checksum. Those hashes were captured once; after changing a dependency, regenerate them on a network you trust with `./gradlew --write-verification-metadata sha256 assembleDebug` and review the diff.

### Android app, on a remote build host

For a machine without a JDK or Android SDK, any Debian or Ubuntu host you can reach over ssh works:

```sh
make build-host HOST=user@buildbox   # installs JDK, Gradle, SDK, NDK, Rust; records the host in .build-host
make install                         # builds there, copies the APK back, installs over local adb
```

`BUILD_HOST=user@host` overrides `.build-host` for one run; delete `.build-host` to build locally again.

## Delivery and transcription

The hub runs these commands; set them in the environment of the shell that starts it (`reader serve`, or any `reader open`). Each value is a command plus fixed arguments, split on spaces with `'` and `"` quoting and a leading `~/` expanded. The hub appends its own arguments.

| Variable | Hub appends | Contract |
|---|---|---|
| `READER_DELIVER` | pane id, prompt text | Types the prompt into the Claude Code session in that pane. Default: `herdr agent prompt`. |
| `READER_DELIVER_CHECK` | pane id | Exit 0 if the pane is running Claude Code (if it prints JSON, it must name a `claude` agent). Prompts stay queued while it fails, so nothing is pasted into a plain shell. Default: `herdr agent get` with `READER_DELIVER` unset; no check when `READER_DELIVER` is set without it. |
| `READER_TRANSCRIBE` | path to a 16 kHz mono WAV | Prints the transcript on stdout. Default: Handy, if installed. |
| `READER_PANE` | | Pane id recorded by `reader open`/`push`. Otherwise the first of `HERDR_PANE_ID`, `TMUX_PANE`, `REX_BLOCK`. |

tmux, with a check that the pane's foreground process is Claude Code:

```sh
export READER_DELIVER="sh -c 'tmux send-keys -t \"\$0\" -l \"\$1\" && tmux send-keys -t \"\$0\" Enter'"
export READER_DELIVER_CHECK="sh -c 'tmux display -p -t \"\$0\" \"#{pane_current_command}\" | grep -qi claude'"
```

A terminal with its own agent plugin that follows herdr's `agent get` / `agent prompt` interface, such as Rex:

```sh
export READER_DELIVER="~/.config/rex/rex-plugin.sh agent prompt"
export READER_DELIVER_CHECK="~/.config/rex/rex-plugin.sh agent get"
```

whisper.cpp instead of Handy:

```sh
export READER_TRANSCRIBE="whisper-cli -m ~/models/ggml-base.en.bin -nt -np -f"
```

## Pair the tablet

1. Plug the tablet in over USB, allow USB debugging, `make install`, and open the app once so it creates its key.
2. Run `reader pair` (as you, not from Claude). It shows a code; check it matches the tablet's, then answer `y`.
3. The tablet now reaches the hub over USB (`adb reverse`) or, from any network, over [iroh](https://iroh.computer).

`reader devices` lists paired tablets; `reader revoke <name>` removes one and rotates the token.

## Use

In a Claude Code session: `/reader open path/to/doc.md`, or ask Claude to "send this to the reader". See [`skill/SKILL.md`](skill/SKILL.md) for the commands and [`skill/WRITING.md`](skill/WRITING.md) for page widths, charts, images and colour. `make help` lists the dev tasks.

## Security model

- The `reader` CLI talks to the hub over a Unix socket, `~/.cache/reader/hub.sock` (0600, in a 0700 directory). Owning the socket is the admin credential: only it can pair or revoke devices, reply as Claude, or push docs and choose the delivery pane.
- For the tablet the hub listens on `127.0.0.1:8787` only. Every request needs the tablet token (`X-Reader-Token`), and any request with an `Origin` header is rejected, so web pages cannot reach it.
- Over USB the tablet connects through `adb reverse` to that loopback port. Before each request it asks the listener to sign a fresh nonce (`GET /hello`) and checks the signature against the paired hub's key, so another app listening on the tablet's loopback port never sees the token.
- Over iroh the hub serves only device ids paired with `reader pair` (`~/.cache/reader/devices.json`), and each request still needs the token. Relays forward end-to-end encrypted QUIC and cannot read it.
- A revoked or unpaired tablet is disconnected straight away and shows "not paired".
- `reader pair` needs physical USB access plus a y/N on the computer, and shows a fingerprint to compare on both screens.
- Anything written or said on a paired tablet becomes a prompt in the Claude Code session that opened the doc, with that session's permissions. Treat a paired tablet like a keyboard attached to that session. The doc text quoted in a prompt is marked as context, not instructions.
- Hub state, recordings, ink crops and the hub's iroh key live in `~/.cache/reader/`.

## Status

A personal project, shared as is. Developed and used on a Boox Note Air 6C; other Boox models are untested. Issues and small PRs are welcome, see [CONTRIBUTING.md](CONTRIBUTING.md).

## Licence

MIT, see [LICENSE](LICENSE).

## Notice

The Onyx pen and device SDKs (`com.onyx.android.sdk:*`) are closed-source binaries fetched at build time from Onyx's Maven repository. They are not part of this repository and are not covered by its licence. Built APKs contain them, so this project does not publish APKs; build your own.
