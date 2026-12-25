<p align="right"><b>English</b> · <a href="README.tr.md">Türkçe</a></p>

<h1 align="center">Taulu</h1>

<p align="center">An Android TV app that turns your television into a home dashboard, a lyrics screen and a digital picture frame.</p>

<p align="center">Android TV · Java · WebView · Node.js (development)</p>

<p align="center">
  <img src="docs/screenshots/ev.webp" alt="Taulu home screen" width="100%">
</p>

<p align="center"><em>All values in the screenshots are sample data. The interface is in Turkish.</em></p>

*Taulu* is Finnish for "painting" or "picture".

## What does it show?

- **Home:** clock, weather, indoor temperature and humidity, and a 3D living room that changes with your lights.
- **Music:** the current track with synced lyrics, from Spotify and HomePod/AirPlay.
- **Art:** a slideshow of classic paintings when the TV is idle.
- **Computer:** CPU, memory and GPU status sent by a Windows agent.
- **Usage:** Claude and Codex usage limits.

| ![Music and lyrics](docs/screenshots/muzik.webp) | ![Art mode](docs/screenshots/tablo.webp) |
| :---: | :---: |
| **Music and lyrics** | **Art mode** |

## How does it work?

The whole product runs in the Android app on the TV box; a computer is needed only for development and installation. A small HTTP server inside the app serves the interface, receives notifications from Apple Home automations and combines the sources.

```text
android/      TV app and embedded server
ui/           Dashboard interface (HTML, CSS, JavaScript)
server/       Sample data server for interface development
pc-agent/     Windows agent that reports computer status (.NET)
tools/        ADB and setup helpers
models/       3D living room model (glTF)
docs/         Architecture and automation documents
```

## Open the interface on a computer

There are no dependencies to install:

```bash
npm start
```

Open `http://localhost:8787`. Keys `1`–`4` switch between the Home, Music, Art and Settings screens. Sample music data is used when `SPOTIFY_CLIENT_ID` is not set.

The development server listens only on this computer. To open it from other devices on your network, set `HOST=0.0.0.0` in `.env` and use the `?k=` address printed at startup. Set `TAULU_KEY` to keep the same key across restarts.

## Android build

You need JDK 17 and the Android SDK. For Spotify, put your own client ID in the `.env` file in the root folder (see `.env.example`).

```bash
cd android
./gradlew assembleDebug
```

The minimum Android version is 7.0 (API 24).

## Privacy and security

- The repository contains no keys, session data or real device addresses. IP addresses in the documents are examples.
- `.env`, `data/` and `pc-agent/config.json` are ignored by Git; keep your own values there.
- The key is generated randomly on the device at first launch (32 hex characters; existing installs keep their key). It is shown on the TV under Settings (Ayarlar).
- Requests from other devices need this key to read data or change settings. Open the interface in a browser as `http://TV_ADDRESS:8787/?k=KEY`; the browser then remembers it in a cookie.
- The server uses unencrypted HTTP and is meant for your home network only. Do not expose the port to the internet.

## Documents

- [Android backend and endpoints](docs/android-backend.md)
- [Apple Home automations](docs/apple-home-automations.md)
- [Music data contract](docs/music-contract.md)

## Credits

The HomePod connection is adapted from [pyatv](https://github.com/postlund/pyatv). Third-party licenses are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Taulu is not affiliated with Apple, Spotify, Xiaomi, Anthropic or OpenAI.

## License

[MIT](LICENSE). Third-party parts keep their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
