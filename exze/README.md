# EXZE

Desktop media downloader: pywebview + React (Liquid Glass UI) + yt-dlp + ffmpeg.

## Get a single EXZE.exe (Windows)
The exe has to be built on Windows. Either:
- **Locally:** install Python 3.10+, double-click `build.bat`. Result: `dist\EXZE.exe`
  (it downloads ffmpeg and the UI libraries first, so the exe works offline, about 150-200 MB).
- **On GitHub:** push this folder to a repo and run the "Build EXZE for Windows" workflow.
  It uploads `EXZE.exe` and `EXZE-Setup.exe` as downloadable artifacts.

For an installer with Start-menu and desktop shortcuts, install Inno Setup and run `iscc installer.iss`
(the GitHub workflow does this for you). Share `EXZE-Setup.exe` with users.
Users need Windows 10/11 with the Edge WebView2 runtime (already included in current Windows).

## Run from source
`pip install -r requirements.txt`, run `python scripts/fetch_assets.py` once, then `python app.py`.

## Notes
- Settings and library live in `%USERPROFILE%\.exze\`.
- "Update yt-dlp" downloads the newest engine into that folder; restart EXZE to use it. Settings shows which version is active.
- Clip a section: only the chosen time range is downloaded. Precise cut re-encodes the clip so the cut is exact.
- Playlists: pick format once, choose which videos, and they download a few at a time (Settings > Simultaneous downloads).
- Sizes marked ~ are estimates. Compression needs ffmpeg with libx265 (the bundled build has it).

## Android APK
The `android/` folder is a native Android app that shows the same UI in a WebView and runs yt-dlp and ffmpeg on the phone
(via the youtubedl-android library). Build it either way:
- **GitHub (no setup):** push this folder to a repo, open Actions, run "Build EXZE Android APK", download the `EXZE-apk` artifact.
  Install `app-universal-debug.apk` on any phone, or the `arm64-v8a` one for most modern phones (smaller).
- **Android Studio:** open `android/`, let it sync, run Build > Build APK(s).

Android notes: needs Android 10+. Files save to Downloads/EXZE. You can share a link from YouTube etc. to EXZE.
Downloads continue in the background with a notification. H.265 compression is desktop-only for now.
The first launch unpacks python and ffmpeg and takes a few seconds. The debug APK is signed with a debug key (fine for personal installs;
Play Store needs a release key).
