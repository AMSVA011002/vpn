# BoxVPN — Android TV VPN client for VLESS

A small, remote-friendly Android TV app that runs a [sing-box](https://sing-box.sagernet.org/) core
(libbox 1.14.2) as an Android `VpnService` and connects using a standard **VLESS** share link
(`vless://…`, the same format used by v2rayTun / v2rayNG / Nekobox).

Built for the **Xiaomi TV Box S (3rd Gen)** (MDZ-32-AA, Amlogic S905X5M, 32-bit Android 14):
the APK ships both `armeabi-v7a` and `arm64-v8a` native libraries.

## Features

- One screen, D-pad / remote friendly; paste the `vless://` link (or send one to the app from
  another app / adb) and press **Connect**.
- VLESS with TLS / uTLS (Chrome fingerprint) / Reality, and `ws`, `grpc`, `http`, `httpupgrade`
  or plain TCP transport — your URI's `sni`, `host`, `path` are used as given.
- Spoofed-SNI links (e.g. `sni=tiktok.us` on a server whose certificate is issued for its own
  hostname) are handled: if TLS fails with a hostname/certificate mismatch, the app retries the
  same profile once with `tls.insecure = true`, keeping the link's SNI — and remembers that for
  the saved link. `allowInsecure=1` / `insecure=1` in the link does the same directly.
- DNS is hijacked into the tunnel and answered over DoH (Cloudflare 1.1.1.1 / Google 8.8.8.8 /
  Quad9) through the proxy; the proxy server's own hostname is resolved by Android's real resolver.
- All apps use the tunnel's DNS: the LAN exclusion list has the tunnel's own subnet
  (`172.19.0.0/30`) cut out, so Android never routes DNS queries to `172.19.0.2` outside the VPN
  (that broke every app using the system resolver while browsers with DoH kept working).
- QUIC (UDP 443) is rejected so apps fall back to TCP immediately.
- Preflight check: before the tunnel starts, the app resolves and TCP-connects to the VLESS server
  on the TV's own network. If the Wi-Fi/hotspot has no internet (Android shows "No internet"),
  it says so plainly instead of showing a green "Connected" with no traffic.
- After 12 s with no traffic, the log reports the real network, whether Android validated it, and
  whether the server is reachable from it.
- Android "Private DNS: Automatic" probes are answered (only DoT to the tunnel's own DNS address
  is refused, so the resolver falls back to plain DNS into the tunnel); a user-set Private DNS
  hostname is proxied normally.
- IPv6 is routed into the tunnel and rejected (no leaks), LAN ranges stay local.
- Live traffic counter, status, and an in-app log.
- Single saved profile; permission prompt handled in-app.

## Install

1. Download the APK that matches the device from the [Releases / `dist`](../../tree/main/dist)
   folder (or the `dist/` folder committed by CI): use `…-armeabi-v7a-debug.apk` for the
   Xiaomi TV Box S 3rd Gen (32-bit OS).
2. Sideload it: `adb install -r app-armeabi-v7a-debug.apk`, or copy it to a USB stick / use the
   *Downloader* app on Google TV.
3. Open **BoxVPN**, paste the `vless://` link, press **Connect**, accept the Android
   "Connection request" dialog.

## Build locally

```bash
./gradlew assembleDebug     # requires JDK 17+, Android SDK platform 36 + build-tools 36.0.0
```

or push to GitHub: `.github/workflows/build.yml` builds the APKs and commits them to `dist/`.

## How it works

| File | Role |
| --- | --- |
| `VlessUri.kt` | Parses `vless://` links into a profile. |
| `SingBoxConfig.kt` | Generates the sing-box 1.14 JSON config (tun inbound, DNS, VLESS outbound, route rules). |
| `Platform.kt` | `io.nekohasekai.libbox.PlatformInterface`: opens the tun, protects core sockets, exposes interfaces and Android's resolver (`localDNSTransport`). |
| `BoxVpnService.kt` | The `VpnService`: builds the tun from sing-box's `TunOptions`, owns the foreground notification. |
| `Tunnel.kt` | Starts/stops `CommandServer` + `CommandClient`, tracks status and traffic. |
| `MainActivity.kt` | Single-screen UI (plain Android views, no AndroidX/Compose). |

The core is `app/libs/libbox.aar` — the sing-box 1.14.2 libbox build from
[3k8d/Zion-Android](https://github.com/3k8d/Zion-Android) (MIT wrapper around upstream sing-box,
GPLv3; see `app/libs/README.md`).
