# Lepsza sieć

An Android app that keeps the phone on the better of two networks: Wi-Fi or mobile data. Android leaves Wi-Fi only when the signal is weak or there is no internet at all. It stays on a strong Wi-Fi that barely works, which is the usual case on a train.

## How it works

- Every 10 seconds (60 with the screen off) it sends a small HTTPS request over both networks and notes the delay and the failures. Every minute or two it also downloads 100 kB to estimate the speed. All of it goes to `speed.cloudflare.com`.
- From that it estimates how long a web page would take. Mobile data has to be clearly better three times in a row to be chosen; a network that stopped answering is left at once.
- A Wi-Fi that is only good enough, while mobile data works well, has to stay good for two minutes before the app returns to it. Every return that did not last doubles that time, up to 16 minutes, so the phone does not hop between networks.
- To switch, it registers as the scorer of the Wi-Fi service and reports the network as unusable, the way Google's own scorer does. Wi-Fi stays connected. When the app stops, crashes or loses root, the Wi-Fi service returns to its own judgement.
- Mobile data has a daily limit and is not used in roaming unless you allow it.

Root is used only to start one small process (`Helper.kt`), which gives root up at once and works as the `adb shell` user. It does two things: it measures, also past an active VPN, and it talks to the Wi-Fi service. Nothing on the system partition is changed.

## Requirements

Android 13 or newer, root (KernelSU, Magisk) and **Settings → Network & internet → Adaptive connectivity** switched on, because Android ignores scorers without it.

## Building

`gradle assembleRelease`. GitHub Actions also runs the unit tests and an end-to-end test on an Android 17 QPR2 emulator with both networks.
