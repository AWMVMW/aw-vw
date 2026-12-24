# AW Remote Workspace

[English](README.en.md) | [简体中文](README.md)

A **self-hosted, LAN-only** toolkit for remotely managing Android phones. Once the agent app is installed on a phone you want to control, you connect from a desktop browser or another phone to:

- View the screen in real time, tap / swipe / type remotely, with audio streamed back;
- Push files, images, videos and music to the phone and open them there;
- Check battery, storage, network and installed apps, and adjust volume / brightness, vibration, flashlight, etc.;
- Manage multiple devices from one place, with QR-code pairing or automatic LAN discovery.

It has three components, communicating over the local network by default:

- **AW Agent (agent app)**: installed on the Android phone being controlled; captures the screen, executes actions and reports status.
- **VW Server (server)**: runs on a PC or server, handles device onboarding, command relay and data storage, and ships with a web control panel.
- **AW Console (controller app)**: an Android controller app; you can also open the web panel directly in a browser.

> For the full feature list and release history, see [CHANGELOG.md](CHANGELOG.md).

## Architecture

```
┌────────────────────┐  /ws/panel?token=   ┌─────────────────────┐  /ws/device/{id}?key&token  ┌────────────────────┐
│  Web control panel │ ◄──────────────────► │  FastAPI server      │ ◄─────────────────────────► │  Android agent      │
│  Browser (SPA page) │   panel session auth│ HTTP + WS on 8000   │   device token + key        │  Kotlin / foreground│
└────────────────────┘                      └─────────────────────┘                              └────────────────────┘
```

- Panel: after logging in, the browser connects to `/ws/panel` with a session token.
- Device: the Android client connects to `/ws/device/{device_id}` with the connection key and a per-device token.

## Features

- **Device onboarding**: connection key, per-device token, QR-code pairing, automatic LAN discovery (UDP beacon), online device overview, auto-reconnect.
- **Remote control & mirroring**: remote gestures, text input, clipboard read/write, screen mirroring, audio stream-back, system quick actions.
- **System control & status**: volume / brightness / ring mode, flashlight, vibration, location, battery / storage / network / device info / installed apps.
- **File & media push**: audio playback and playlist management, images, videos / documents / archives, web links, download history and dedupe.
- **Accounts & audit**: panel login with password change, masked credentials, operation audit, historical login devices, hidden admin entry.
- **Background keep-alive**: foreground service, boot auto-start, battery / notification / autostart guidance, older Android compatibility.
- **UI & localization**: three theme modes, four accent colors, Simplified Chinese / English / Traditional Chinese, card-based layout.
- **Ops & updates**: built-in OTA, runtime logs and crash log export, data export.

> Capabilities restricted by the Android system (Wi-Fi / Bluetooth toggles, screenshots, lock screen, unlock, etc.) and planned items are listed in [CHANGELOG.md](CHANGELOG.md) ("System-limited capabilities" and "Planned / TODO").

## Quick start

### Server

```bash
cd server
pip install -r requirements.txt

# Optional: copy the config and change the connection key
cp .env.example .env

# Start (HTTP + WebSocket share port 8000)
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

- Panel: `http://localhost:8000`
- LAN access: put the phone and PC on the same Wi-Fi, then open `http://<your LAN IPv4>:8000` (find the IP with `ipconfig`).
- On Windows you can also run `server/start-server.bat` directly.

### Android client

#### Option 1: Build with Android Studio
1. Open the `client/` directory in Android Studio.
2. Sync the Gradle project (JDK 17).
3. Connect an Android device or start an emulator, then run the app.

#### Option 2: Build from the command line

```bash
cd client
# Windows: gradlew.bat assembleDebug
# Linux / macOS: ./gradlew assembleDebug
gradlew.bat assembleDebug
# APK output: app/build/outputs/apk/debug/app-debug.apk
```

> Requires JDK 17 (Gradle 8.2); `minSdk 22` (Android 5.1), `compileSdk 34`.

### Connect

1. Make sure the PC and phone are on the same LAN.
2. Start the server.
3. On the Android client, enter the server address (e.g. `http://192.168.1.100:8000`) and connection key, or pair by QR code.
4. After connecting, pick a device in the panel to control; grant accessibility, overlay and other required permissions when prompted.

## Security notes

- **Connection key**: the agent and panel must use the same key to establish the WebSocket connection.
- Default key: `AwAgent2026` (change it via `.env`).
- Default panel account: `admin` / `12345678` (override with `PANEL_ADMIN_USER` / `PANEL_ADMIN_PASSWORD`; change the password on first login).
- An invalid key / token causes the WebSocket connection to be rejected (close code 4001).
- The panel uses a session login token; devices use independent tokens. Credentials are masked in the UI by default.
- Before production / public deployment, change the default key and restrict CORS origins.

## Project structure

```
aw-vw/
├── server/                          # Server
│   ├── app/
│   │   ├── main.py                  # Entry + panel/device WebSocket
│   │   ├── auth.py                  # Session / device token / key check
│   │   ├── discover.py              # UDP beacon LAN discovery
│   │   ├── storage.py               # SQLite audit and command records
│   │   ├── apkmeta.py               # APK version parsing
│   │   ├── upload_dedupe.py         # Upload dedupe
│   │   ├── routers/                 # devices / commands / audio / files / images / status / ops
│   │   └── static/
│   │       └── index.html           # Web control panel (single file)
│   ├── uploads/                    # Uploaded files and OTA packages
│   ├── .env.example                 # Config template
│   ├── requirements.txt
│   └── start-server.bat
├── client/                          # Android (Kotlin)
│   ├── app/                        # AW Agent (agent)
│   │   └── src/main/
│   │       ├── AndroidManifest.xml
│   │       ├── java/org/aw/agent/
│   │       └── res/                # Layouts / icons / trilingual strings / XML
│   ├── controller/                 # AW Console (controller, WebView shell)
│   ├── build.gradle
│   └── gradle/wrapper/
├── README.md
├── README.en.md
├── CHANGELOG.md
├── LICENSE
├── CONTRIBUTING.md
└── SECURITY.md
```

## Tech stack

- **Server**: Python 3.10+, FastAPI 0.104, Uvicorn 0.24, WebSockets, psutil, qrcode, Pillow, python-dotenv, python-multipart.
- **Frontend**: plain HTML / CSS / JavaScript (single-file panel).
- **Client**: Kotlin, AndroidX (AppCompat / MaterialComponents), OkHttp WebSocket, ZXing QR scanning.

## Docs & license

- [CHANGELOG.md](CHANGELOG.md): features and release history.
- [CONTRIBUTING.md](CONTRIBUTING.md): dev environment, branch strategy and commit conventions.
- [SECURITY.md](SECURITY.md): security policy and vulnerability reporting channel.
- License: [MIT](LICENSE).
