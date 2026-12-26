# Walker Island

A Dynamic Island for Android: a pill around your front camera cutout showing live content in four stages — **Compact** (cells left/right of the camera), **Line** (one-line peek), **Expanded** (full detail view), and Hidden.

Built with Kotlin + Jetpack Compose. The host is an accessibility-service-anchored overlay (`WindowManager` windows centred on the measured camera cutout, with a companion accessibility-overlay touch window so taps in the status-bar strip register). A priority controller owns the stage machine (peek/expand/collapse timers, sticky expanded focus); plugins only publish items:

- **Time & battery** — pinned cells beside the camera.
- **Notifications** — mirrored from the notification listener, with the notification's own action buttons in the expanded view, swipe-to-dismiss, and high-importance Line peeks.
- **Media** — now-playing from active media sessions, with artwork and transport controls.
- **Flashlight** — indicator while the torch is on (tap to toggle).
- **Weather** — from [Walker Climate](https://github.com/johnwalk61/walker-climate)'s shared data provider.
- **House status** — from [Walker Info](https://github.com/johnwalk61/walker-info)'s shared provider: attention items (using Info's own severity rules), who's home, next waste pickup.

Tap the pill to expand, swipe down to expand, swipe up inside the expanded view to collapse. Pill height and camera position are adjustable in setup; the compact stage is the camera height by default.

## Optional: hide status-bar icons while expanded

With [Shizuku](https://shizuku.rikka.app/) running and permission granted, Walker Island can hide the clock, notification icons and system icons while the island is expanded (via `IStatusBarService` disable masks over Shizuku, cleared per-token on collapse). Setup shows Shizuku's state (not installed / not running / grant). Without Shizuku the feature simply stays off.

## Setup

Walker Island needs three grants, all walkable from its setup screen:

1. **Display over other apps** (the overlay window),
2. **Accessibility service** (lifecycle anchor — it does not read screen content, `canRetrieveWindowContent=false`),
3. **Notification access** (notification mirroring + media sessions),

plus battery-optimization exemption so Android doesn't kill it. Weather/house plugins light up automatically when Walker Climate / Walker Info are installed.

## Build

JDK 21 + Android SDK:

```bash
./gradlew assembleRelease
```

The signed release APK lands at `app/build/outputs/apk/release/app-release.apk`. Release signing uses a local `keystore.properties` + `signing/*.jks` (both gitignored), mirroring the other Walker apps.

## Credits

Architecture inspired by [sameerasw/Overcast](https://github.com/sameerasw/Overcast) and [sameerasw/Essentials](https://github.com/sameerasw/essentials) (host + plugins + stage machine). Weather and house data come from the sibling Walker apps' read-only providers.
