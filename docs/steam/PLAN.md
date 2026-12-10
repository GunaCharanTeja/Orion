# Steam in Orion

Goal: full Steam on Snapdragon and MediaTek phones, better than DroidDeck.

## The route: Valve's own Windows client, hosted without its window

    Orion (Kotlin, app/.../steam): sign-in, owned library, downloads     (JavaSteam, MIT)
        |  refresh token, handed over once in a file
    dockhost.exe in the container                                        (steamdock/, GPL-3.0-or-later)
        |  loads Valve's steamclient64.dll, fetched from Valve on the phone
    Game started by Valve's client, with its own licence check and DRM
        |
    Graphics: Snapdragon: Turnip + DXVK / VKD3D.  Mali: our wrapper + BCn layer + DXML.

This is Madeira Dock, which BCD (iOS, also Wine + FEX) uses.

## State on 2026-12-05

**Steam works end to end on the phone** (CPH2763, Mali-G615, Proton 11 ARM64EC): password sign-in with an e-mailed
code, library of 11 games, Valve's client unpacked, a demo downloaded (266 MB), Play: Valve's client signed in online,
confirmed the licence and started the game, which reached its first screen.

Found on the way and fixed:
- A sign-in lost its connection while the code was read in a mail app (reconnect, own approval polling).
- Valve's packages carry 20 bytes before the zip proper; `ZipInputStream` then reports no files, silently.
- Control run without `PROTON_DISABLE_LSTEAMCLIENT=1`: `load-client-error=998`. The variable is needed and enough.

Seen later the same day: Portal: First Slice (Direct3D 9 on DXML) plays; delete, stop/continue and verify; a start with no
network at all; the friends list signing in as Invisible and answering a status change. Orion's own downloader
(`SteamFetch`) replaced JavaSteam's.

| Part | Where |
|---|---|
| Sign-in: code (QR or "open in the Steam app") or password with Steam Guard; token under the Android Keystore | `SteamSession`, `SteamAccount` |
| Owned library from the account's licences | `SteamSession.ownedApps`, `SteamLibrary` |
| Download, update, verify, uninstall; `appmanifest_<id>.acf` and owner records | `SteamDownloads`, `SteamDownloadService`, `SteamData` |
| Valve's client files: pinned January 2026 build, once for all containers, linked into each | `SteamClientFiles` |
| Play: an ordinary library card; the container runs the dock; its report is read for errors | `SteamPlay`, `SteamLaunchWatch` |
| Screens: Settings > Steam and "From Steam" on Add a game | `ui/SteamScreen`, `ui/SteamModel` |
| Achievements: list per game, banner on unlock; Valve's files are only read | `SteamAchievements`, `AchievementWatch` |
| Cloud saves: Orion compares, gets and sends them (the client does not); automatic sync is opt-in per game | `CloudFiles`, `SteamCloudSaves`, `ui/CloudScreen` |
| Offline: dock asked for an offline sign-in when there is no network; the game page says whether it is ready | `SteamOffline` |
| Friends: off unless a status is chosen; list, invite, join in the in-game menu | `DockFriends`, `FriendsStatus`, `ingame/FriendsPage` |

Games live in the app's own storage (`files/steam/client/steamapps`). A container reaches Steam's folder through a
symbolic link at `C:\Program Files (x86)\Steam`; deleting or duplicating a container does not follow it.

## Our Wine

- No change needed: the probe passes on the Wine Orion ships.
- A Steam launch sets `PROTON_DISABLE_LSTEAMCLIENT=1`: without it `dlls/ntdll/loader.c` (`import_dll`) rewrites the
  `tier0_s64.dll` / `vstdlib_s64.dll` imports of `steamclient64.dll` to `ntdll.dll`.
- The `lsteamclient` redirect is already opt-in (`WINE_LSTEAMCLIENT`). Keep `lsteamclient` until the dock works;
  removing it later also means changing the wcp workflow, which requires it in the arm64ec layer.
- BCD guards a loader hang (`arm64ec_notify_image_map`) that is in their Wine; ours has no such function.

## Phone checks still to do

1. Cloud saves: writing a fetched save into a game, sending (changes the owner's cloud: only with their word), a
   conflict, automatic sync around a real session. Both clouds seen so far were empty.
2. A real achievement unlock while playing (the banner has only been seen through a temporary preview call).
3. Friends with a second account: list with people in it, invite, accept, join (steamdock/docs/INVITE_TESTING.md).
4. Quit a running game from inside: the session should close by itself and return to the library.
5. A brand-new large download on Wi-Fi; download to a chosen folder; pause from the notification; waiting for network.
6. QR sign-in with approval in the Steam app on the same phone; controller use of the Steam page.

The no-sign-in probe: client files in `C:\SteamTest`, a shortcut running `C:\windows\system32\dockhost.exe` with
`PROTON_DISABLE_LSTEAMCLIENT=1 MADEIRA_STEAM_HOST_PROBE=1 MADEIRA_STEAM_HOST_SESSION=1
MADEIRA_STEAM_HOST_CLIENT_DIR=C:\SteamTest MADEIRA_STEAM_HOST_LOG=C:\steam-probe.txt`; pass: `probe-result=0`.

## Also done since (checked against the code, 2026-12-10)

| Part | Where |
|---|---|
| DLC: choose what comes with a game, add it later; sizes and "on the phone" | `ui/SteamScreen` (Extra content), `SteamDownloads` (`dlc`) |
| Versions: beta branches and older releases, with their notes; a new install can start on one | `ui/SteamScreen` (Version), `SteamData.versions`, `SteamDownloads` (`branch`) |
| Anti-cheat warning before an install | `AntiCheat`, `SteamFetch` |
| Game updates: "update available", offline notices, update from the page | `SteamScreen`, `SteamDownloads` |
| Save backups for any game | `SaveBackups` |
| Games left on the phone before a reinstall are taken up again after sign-in | `SteamAdopt` |
| Orion's own downloader: pause, resume, verify, time left | `SteamFetch` |

## Not done

- Download language (always English: `LANGUAGE` in `SteamDownloads`, `SteamAdopt`).
- Redistributable install scripts (Visual C++, DirectX that a game's own files ask for).
- Workshop.
- Invite notices outside the Friends page.
- Newer client builds (202609, 202611): the dock accepts the pinned 202601 only.
- GOG and Epic.

## Rules

- No Steam emulators, DRM unpackers or stubs. Games run only with the owner's own account and licence.
- No Valve files in the APK or on our servers: the phone fetches them from Valve.
- Passwords are never stored.
- Credits must carry: Madeira Dock (125hz, GPL-3.0-or-later) and
  "Includes work from BCD by thebcd69 (https://github.com/thebcd69/bcd-games)".

## Risks

- The dock drives undocumented client interfaces and accepts only pinned client builds. Whether Valve minds, and any
  risk to accounts, is unknown: use a spare account for first tests.
- Games with kernel anti-cheat will mostly not run. Direct3D 12 on Mali is the weakest path.
