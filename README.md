<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/wordmark-alpha-white.png">
    <img src="art/wordmark-alpha-black.png" alt="Chats" width="45%">
  </picture>
</p>
<p align="center">
  All your Chats, finally, on the Light Phone III.
</p>
<p align="center"><a href="https://ko-fi.com/fenleon">
  <picture><source media="(prefers-color-scheme: dark)" srcset="art/coffee-hand-filled-alpha-white-steam.png"><img src="art/coffee-hand-filled-alpha-white.png" alt="Hand holding Coffee" height="50" style="vertical-align: middle;"></picture>
  <picture><source media="(prefers-color-scheme: dark)" srcset="art/buy-me-a-coffee-alpha-white.png"><img src="art/buy-me-a-coffee-alpha-black.png" alt="Buy Me A Coffee" height="40" style="vertical-align: middle;"></picture>
  <img src="art/ok-hand-filled-alpha-white.png" alt="OK Hand" height="50" style="vertical-align: middle;"></a></p>




# Chats
A messaging tool for the Light Phone III. Connects all your chats, WhatsApp, Signal, Telegram, and more into one quiet, text-first interface. Log in with a [Beeper](https://beeper.com) account or a Matrix homeserver. Everything is end-to-end encrypted.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/bubbles-line-alpha-white.png">
    <img src="art/bubbles-line-alpha-black.png" alt="Telegram, WhatsApp, and Signal speech bubbles" width="55%">
  </picture>
</p>

## Features

- Connect to all your **Networks** through your Beeper account: WhatsApp, Instagram, Telegram, Signal, Messenger, X, Google Messages (SMS/RCS), Google Chat, Google Voice, LinkedIn, Discord, Slack
- 1:1 and group chats, with archive, pin, mute, search, reactions, delivery status support
- Messages sync while Chats is open; the phone stays fully quiet when you close it
- Voice-note playback
- End-to-end encrypted, with device verification

This `main` branch is the LightOS **Tool Library** build: a single scanned tool
module, buildable by Light's own pipeline. Background sync, notifications, and
photo/voice-note *sending* are planned follow-ups (see *Branches* below).

## Install

Until Chats is available in the Tool Library, installs go through the sideload route. The APK is signed with a development key, so it needs the community-ADB sideload route and the most permissive external-tools tier on the phone:

1. Download the latest APK from [Releases](https://github.com/fenleon/chats/releases/latest)
2. Enable USB debugging (Settings → Developer options) and install it: `adb install -r app-release.apk`
3. Set Developer options → External tools → **All tools**
4. Open Chats from the toolbox and log in with your Beeper account from Settings

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/padlock-line-alpha-white.png">
  <img src="art/padlock-filled-black-on-white.png" alt="A padlock holding an envelope with a heart on it" width="20%">
  </picture>
</p>

## Build

```bash
tools/build --dir chats :tool:assembleDebug      # from the workspace root
tools/build --dir chats :tool:assembleRelease    # release (R8-minified)
```

The build consumes `../light-sdk` as a composite build; the SDK's chat service methods are additive patches carried in the workspace's fork of the SDK.

## Branches & releases

- **`main`** — the Light-built release line: the stripped Tool Library build (this README). Sync runs while the app is open; notifications and photo/voice-note sending are planned follow-ups.
- **`dev`** — the full-featured development build for sideloading: background sync, notifications, photo/voice-note sending.

Both are released together when an update affects them, under one shared, increasing version code. Which build you have is easiest to tell by behavior (notifications on = `dev`).

## Credential storage

The Matrix access token gives full, non-expiring access to the account (read, send, add devices), so it isn't kept in plaintext:

- **Sealed in Trixnity's store.** The session's access and refresh tokens are encrypted with AES-256-GCM using a key created in the Android Keystore (the approach of the SDK's `authenticator` example) before Trixnity writes them to its `Authentication` row (`SealedAuthProviderData.kt`, `KeystoreTokenCipher.kt`). Raw requests that need the bearer (Beeper's bridge provisioning API) decrypt it in memory. `dev` uses the same key and format, so switching lines keeps the session.
- **No second copy.** Earlier builds also kept the token in `chats_account.properties`. That copy is no longer written, and it's removed on the first restore after updating, when a plaintext `Authentication` row is also re-written sealed.
- **Login traffic isn't logged.** With verbose logging on, `/login`, `/refresh`, `/register` and `/account/password` bodies are left out of the `HTTP-TRAFFIC` logcat lines.

What this doesn't cover:

- **The rest of the Room store is still plaintext**: message history, the Olm/Megolm session keys and the cached cross-signing / key-backup secrets. Trixnity fixes the Olm pickle key at `null`, its secrets repository is internal, and SQLCipher isn't on Light's dependency allowlist. A copy of the store taken off the phone is still sensitive. It just no longer carries a usable session.
- **Code running as the app** can use the Keystore key. That includes an update signed with the same key: while APKs are signed with the public `lightsdk-dev` key, anyone who can install on the phone can push an update under the same package and read the token. A Light-signed Tool Library build fixes that.
- **Debuggable builds** give `run-as` a shell as the app. It can't read the token from disk anymore, but it can run code as the app. Turn USB debugging off when not developing.
- **Downgrading** to a build from before sealing can't read the sealed session (neither can a store copied without its Keystore key). Clear the app's storage, then log in again.
- **If the token leaks**, log the "Chats (Light Phone)" session out from another client (or Beeper's device list) to revoke it.

## Limitations

- Bridged networks (WhatsApp, Instagram, ...) arrive through Beeper, an unofficial path, not an official Meta client.
- Requires the **All tools** external-tools tier on a real Light Phone III (dev-signed APKs are treated as unknown by LightOS).
- On `main`, messages arrive only while Chats is open (screen on); there are no notifications and no photo/voice-note sending yet.

## Legal

Chats is an independent, unofficial open-source project, not affiliated with or endorsed by The Light Phone, Inc., or Beeper. The Matrix protocol engine is [Trixnity](https://github.com/benkuly/trixnity) (Apache-2.0). Licensed under the [MIT License](LICENSE).

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/so-many-chats-alpha-white.png">
    <img src="art/so-many-chats-alpha-black.png" alt="So many chats" width="30%">
  </picture>
</p>

<p align="center">Support my work by leaving me a <a href="https://ko-fi.com/fenleon">tip</a> or  <a href=https://github.com/sponsors/fenleon">sponsoring me</a>. A little goes a long way.</p>
