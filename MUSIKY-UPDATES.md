# MUSIKY updates (no private server)

The Android app checks the latest public GitHub Release on startup/resume (at most once per six hours, unless manually requested) and schedules a daily network-constrained background check. The user can enable notifications in Settings. Android may delay jobs, particularly after force-stop, battery restriction or no connectivity.

## Publishing
1. Build and test a signed release APK using Android Studio. Keep the release keystore and its password in secure private backups; never commit the key.
2. Increment versionCode and versionName in app/build.gradle.kts. This branch uses 2 and 1.1.
3. On GitHub Releases publish a non-draft, non-prerelease release tagged build-N, where N is the APK versionCode. Name the uploaded asset MUSIKY.apk.
4. The update notification and in-app prompt open the official release page. Users download the APK and approve the Android install themselves. No silent installation.
5. To test, install signed build 2, then publish signed build 3 with tag build-3. Both must have com.musiky.player and the same signing certificate. Debug APKs signed by a different key cannot be upgraded in place by a release APK.
6. Settings > Check for updates performs a manual check. Settings > Update notifications controls notification permission. Test both and verify saved playlists survive installation.

The repository must be publicly accessible. The APK must not contain GitHub tokens, credentials, or private signing keys. GitHub availability and rate limits still apply; no push delivery or guaranteed instant notifications. Do not publish a release until it passes device tests.

## Device checks
- New install: skip/complete tour; allow or deny audio access; retry scan from Settings.
- Import selected audio and a folder; lock screen and play local and online tracks; test back gesture.
- Artist follow/unfollow, pagination, favorite add/remove and automatic favorite, stats graph/table, lyric preview Save.
- Equalizer/bass controls depend on supported device audio effects; gapless depends on audio source. Crossfade is not implemented yet.
- Test update checker with a real published release and matching signing keys.
