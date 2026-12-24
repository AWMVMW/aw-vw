# Security Policy

[English](SECURITY.en.md) | [简体中文](SECURITY.md)

## Supported versions

This is a personal, non-commercial open-source project. Security attention is provided only for the latest released stable branch (currently the 1.40.x series). Older historical versions are not retroactively patched.

## Reporting a vulnerability

If you find an exploitable security issue (e.g. unauthorized access, authentication bypass, command injection, sensitive information disclosure), **do not** disclose reproducible details in a public issue or discussion.

Please contact the maintainer privately (email: awmvmw@gmail.com) and include:

- Affected module and version;
- Reproduction steps and impact scope;
- An optional suggested fix.

The maintainer will review and assess a fix as soon as possible. This project is maintained in spare time, so **no SLA is promised** and response may take a while.

## Deployment security guidance

- Before going live, change the default connection key `CONNECT_KEY` and the default panel account password; do not keep the factory defaults.
- Panel login credentials, device tokens and connection keys are sensitive; do not commit them to the repository or post them in public discussions.
- For public-facing deployment, restrict source access and tighten CORS; this project is designed for self-hosted LAN use by default.
- Grant the accessibility, overlay and device-admin permissions required by the agent on demand, following the system prompts.

## System limits that are not vulnerabilities

The following are constrained by the Android permission model and are not defects of this project: restricted Wi-Fi / Bluetooth toggles, screenshots requiring MediaProjection authorization, lock screen requiring device admin, and inability to unlock the screen without root. See "System-limited capabilities" in [CHANGELOG.md](CHANGELOG.md) for details.
