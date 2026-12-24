# AW Remote Workspace

[English](README.en.md) | [简体中文](README.md)

A **self-hosted, LAN-only** toolkit for remotely managing Android phones. Once the agent app is installed on a phone you want to control, you connect from a desktop browser or another phone to:

- View the screen in real time, tap / swipe / type remotely, with audio streamed back;
- Push files, images, videos and music to the phone and open them there;
- Check battery, storage, network and installed apps, and adjust volume / brightness, vibration, flashlight, etc.;
- Manage multiple devices from one place, with QR-code pairing or automatic LAN discovery.

It has three components, communicating over the local network by default:

- **AW Agent (agent app)**: installed on the Android phone being controlled; captures the screen, executes actions and reports status.
- **VW Server (standalone server)**: Python FastAPI backend running on a PC or server, handling device onboarding, command relay and data storage, with a built-in web control panel.
- **AW Console (controller app)**: an Android controller app that **ships with a built-in local server** (Kotlin / NanoHTTPD); it starts the local embedded service by default and can control devices directly, or act as a shell connecting to the standalone server. You can also open the web panel directly in a browser.

> For the full feature list and release history, see [CHANGELOG.md](CHANGELOG.md).

## Architecture

The server capability has two parallel implementations, matching two deployment setups:

**Setup A: embedded server in the controller (`client/controller`, no PC backend needed)**

```
┌──────────────────────────────────────┐  /ws/device/{id}?key&token  ┌────────────────────┐
│  AW Console (controller app)          │ ◄─────────────────────────► │  Android agent      │
│  Embedded server HTTP 18080 / WS 18081│   device token + key        │  Kotlin / foreground│
│  Embedded panel + auth / accounts / audit│                          │                    │
└──────────────────────────────────────┘                              └────────────────────┘
```

**Setup B: standalone Python backend (`server/`)**

```
┌────────────────────┐  /ws/panel?token=   ┌─────────────────────┐  /ws/device/{id}?key&token  ┌────────────────────┐
│  Web control panel │ ◄──────────────────► │  FastAPI server      │ ◄─────────────────────────► │  Android agent      │
│  Browser (SPA page) │   panel session auth│ HTTP + WS on 8000   │   device token + key        │  Kotlin / foreground│
└────────────────────┘                      └─────────────────────┘                              └────────────────────┘
```

- Panel: after logging in, the browser or Console connects to `/ws/panel` with a session token.
- Device: the Android client connects to `/ws/device/{device_id}` with the connection key and a per-device token.
- The two backends share the same auth, account, device token, command delivery and audit semantics, so the panel and agent interoperate across either setup.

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

### Setup A: embedded server in the controller (simplest, no PC backend)

> This setup has no PC backend and no standalone config file or `.env` entry. The embedded service listens on fixed ports 18080 (HTTP) / 18081 (WS); enter the address and key when pairing the agent.

1. Install **AW Console** on another Android phone; on launch it starts the local embedded service by default.
2. Put the agent and controller on the same Wi-Fi; on the agent enter the controller's address (e.g. `http://192.168.1.100:18080`) and connection key, or pair by QR code.
3. Pick a device in the Console panel to control; grant accessibility, overlay and other required permissions when prompted.

### Setup B: standalone Python backend (`server/`)

```bash
cd server
pip install -r requirements.txt

# Optional: copy the config and change the connection key
cp .env.example .env

# Start (HTTP + WebSocket share port 8000)
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

- Panel: `http://localhost:8000` (8000 is the PC backend's shared HTTP + WS port; the embedded phone setup uses 18080 instead)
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

1. Put the agent and the controller (or standalone backend) on the same LAN.
2. Embedded setup: Console starts automatically and serves on `18080`; standalone setup: start the `server/` backend first.
3. On the Android agent, enter the server address (embedded `http://<controller LAN IPv4>:18080`, standalone `http://<backend LAN IPv4>:8000`) and connection key, or pair by QR code.
4. After connecting, pick a device in the panel to control; grant accessibility, overlay and other required permissions when prompted.

## Security notes

- **Connection key**: the agent and panel must use the same key to establish the WebSocket connection. Both setups ship with the default key `AwAgent2026` and panel account `admin` / `12345678`; change the password on first login.
- **Standalone Python backend (PC / server, port 8000)**: the connection key, panel account, port and bind host can be overridden on the PC via `server/.env` (or the matching environment variables) — `CONNECT_KEY`, `PANEL_ADMIN_USER`, `PANEL_ADMIN_PASSWORD`, `SERVER_PORT`, `SERVER_HOST`; restart the service after changes.
- **Embedded controller (Android AW Console, ports 18080 / 18081)**: the key, panel account and ports are built-in app constants (see `ServerConfig.kt` in `client/controller`). The phone exposes no `.env` file or environment-variable entry, so they cannot be changed on-device; to alter them you must edit the source and rebuild the APK.
- An invalid key / token causes the WebSocket connection to be rejected (close code 4001).
- The panel uses a session login token; devices use independent tokens. Credentials are masked in the UI by default.
- Before production / public deployment, change the default key and restrict CORS origins.

## Project structure

```
aw-vw/
├── server/                          # Standalone server (Python FastAPI)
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
│   ├── controller/                 # AW Console (WebView shell + embedded local server)
│   │   └── src/main/
│   │       ├── java/org/aw/console/server/   # Embedded local server (HTTP 18080 / WS 18081, aligned with the FastAPI backend)
│   │       └── assets/index.html            # Embedded single-file panel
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

- **Standalone server**: Python 3.10+, FastAPI 0.104, Uvicorn 0.24, WebSockets, psutil, qrcode, Pillow, python-dotenv, python-multipart.
- **Embedded controller server**: Kotlin, NanoHTTPD 2.3.1, blocking WebSocket, local SQLite persistence.
- **Frontend**: plain HTML / CSS / JavaScript (single-file panel).
- **Client**: Kotlin, AndroidX (AppCompat / MaterialComponents), OkHttp WebSocket, ZXing QR scanning.

## Docs & license

- [CHANGELOG.md](CHANGELOG.md): features and release history.
- [CONTRIBUTING.md](CONTRIBUTING.md): dev environment, branch strategy and commit conventions.
- [SECURITY.md](SECURITY.md): security policy and vulnerability reporting channel.
- License: [MIT](LICENSE).
