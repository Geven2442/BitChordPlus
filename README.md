# BitChord+ Refresher (Windows)

Keeps sideloaded apps on an iPhone/iPad from expiring. Runs in the background from logon; when the
device is plugged in by USB and was last signed more than 4 days ago, it re-signs and reinstalls
LiveContainer + SideStore, standalone SideStore and home-screen BitChord+ (updated to the newest
build), with the Apple ID already saved in iloader, and puts SideStore's pairing file back.

- Double-click `BitChordRefresher.exe` once to set up (asks for the Apple ID email).
- `BitChordRefresher.exe now` refreshes connected devices right away.
- `BitChordRefresher.exe uninstall` removes the start-at-logon entry.
- Settings and log: `%LOCALAPPDATA%\BitChordRefresher` (`config.json`: `channel` = auto/stable/nightly).

Needs the Apple Mobile Device service (iTunes) and iloader's saved login.

Pairing, signing and sign-in follow [iloader](https://github.com/nab138/iloader) (MIT, © 2025 nab138)
and use its library isideload (MIT).
