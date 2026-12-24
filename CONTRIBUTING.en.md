# Contributing

[English](CONTRIBUTING.en.md) | [简体中文](CONTRIBUTING.md)

Thanks for your interest! This is a personal, non-commercial, self-hosted remote workspace (AW / VW). Issues and improvements are welcome.

## Development environment

### Standalone server (`server/`)

- Python 3.10+
- Dependencies: `pip install -r requirements.txt`
- Run locally: `uvicorn app.main:app --host 0.0.0.0 --port 8000` (on Windows you can also run `start-server.bat`).
- Config: copy `.env.example` to `.env` and adjust the connection key and port as needed; `.env` is not committed.

### Android (`client/`)

- JDK 17, Gradle 8.2, Android SDK (compileSdk 34 / minSdk 22)
- Two modules: `:app` (AW Agent agent) and `:controller` (AW Console controller, with the embedded local server).
- Build from the command line:

```bash
cd client
./gradlew assembleDebug
# :app         output: app/build/outputs/apk/debug/app-debug.apk
# :controller  output: controller/build/outputs/apk/debug/
```

> Note: Gradle 8.2 is not compatible with JDK 24/25; explicitly use JDK 17 when building.

## Branching strategy

- `main`: stable, releasable branch; tagged with semantic versioning (`vMAJOR.MINOR.PATCH`).
- `dev` (or feature branches): day-to-day development and merging new features; work-in-progress changes are allowed here.
- Open changes from a feature branch and merge back to `main` after review.

## Commit messages

Follow Conventional Commits, with a short English or Chinese summary:

- `feat:` new feature
- `fix:` bug fix
- `docs:` documentation change
- `refactor:` refactor (no behavior change)
- `chore:` build, dependency or engineering config
- `i18n:` localization strings

Example: `fix: crash on "check update" when already on the latest version`

## Before submitting

- The standalone server and both Android modules build and start; basic connection and command delivery work.
- When adding or changing UI strings, keep the three locales (Simplified Chinese / English / Traditional Chinese) in sync.
- Do not commit `.env`, keys, tokens, `build/` artifacts, APKs or local runtime logs (`.gitignore` already covers these).
- For changes involving permissions, authentication or device control, describe the relevant system restrictions and authorization prerequisites in the description.

## Feedback & issues

- Feature requests and bug reports: please open an issue with reproduction steps, device model, system version and relevant logs.
- Security issues should go through the private channel in [SECURITY.md](SECURITY.md); do not disclose exploitable details publicly.
