# Walker Island — pending verifications & ideas

## Verify live when convenient

- **Navigation glance (v1.13):** start real turn-by-turn navigation in
  Maps/Waze; pill should show direction + distance (e.g. ➡️ `800 m`),
  tap the cell for the full instruction. Cannot be faked from adb —
  shell cannot post `category=navigation` notifications (permission denied).
- **Timer/stopwatch (v1.12):** start a timer in the Clock app; pill
  should show a ticking ⏱ countdown, jump priority in the final minute,
  tap cell for expanded view with progress bar. Shell `SET_TIMER`
  intent is unresolvable from adb, so only testable from the Clock app.
- **Download progress (v1.12+, second pill in v1.18):** verified live
  with the test-progress notification and a real Syncthing sync at 93%.
  Per-app ignore list added in v1.19 (Syncthing ignored by user choice).
- App-release debug builds are installed on the Pixel 9 for testing;
  GitHub releases carry the signed APKs.

## Future ideas from Essentials/Island (not yet implemented)

- **Inline replies:** RemoteInput text field in the expanded
  notification (window becomes focusable while typing). Needs a real
  messaging notification to test against.
- **Call enhancements:** live call-duration ticking and
  speaker/Bluetooth routing buttons in the expanded call item (basic
  mirroring with the notification's own answer/end actions exists).
- **Brightness slide gesture** on the pill (needs the special
  modify-system-settings grant first); volume/track-skip slides exist.
- **Skipped deliberately:** cell-signal glance and connected-devices
  glance (permission friction), caffeinate/keep-awake (battery drain),
  Starlink / Travel ETA / Conscious Gate / Brief (niche or
  Essentials-app-specific).

## Device state worth knowing (Pixel 9, as of v1.16)

- User's own settings in prefs: battery ON, media ON, timer/alarm OFF,
  pill width 359dp, opacity 90%, custom compact order (time first),
  calendar selection ids 1,3,5, system heads-up suppression ON.
  Don't "fix" these — they're the user's choices.
- Quirk: `am force-stop` can prune Walker Island from
  `enabled_accessibility_services` (service then never rebinds).
  Avoid force-stop in tests; if pruned, restore by appending
  `com.walker.walkerisland/com.walker.walkerisland.IslandAccessibilityService`
  to the secure setting and toggling it.
- Many competing island apps/services share this phone (Essentials,
  ExpressiveCutout, Panels, mtisland, sameerasw.island was uninstalled);
  overlapping pills/clocks may come from those, not Walker Island.
