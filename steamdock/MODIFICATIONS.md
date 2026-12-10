# Orion's copy of Madeira Dock

`dockhost.exe` loads Valve's own Steam client inside the container, signs in with the owner's own token and asks the
client to start an installed game. It emulates nothing and removes no protection (`README.md`).

Copied on 2026-12-05 from:

- Madeira Dock, Copyright 2026 125hz, GPL-3.0-or-later with the Madeira Converter Exception:
  <https://github.com/thebcd69/bcd-dock>, commit `f3e7b024e1735333fb2c26504bca155adb0b6196`
  (a fork of <https://github.com/willfaust/madeira-dock>).
- The changes of BCD, <https://github.com/thebcd69/bcd-games>, commit `39baf94108e269ce1c0f449d8421d4e805f5c767`: the
  scripts in `patches/`, applied to `src/` on 2026-12-05 in the order BCD's build runs them. Each script's header names
  its authors and licence; the files marked "BCD Material" carry the terms in `patches/LICENSE-BCD.md`.

Includes work from BCD by thebcd69 (https://github.com/thebcd69/bcd-games)

Orion's own changes: `build.sh` replaces the upstream build scripts.
The CEG test in `tests/test-validation.c` follows the "already prepared" change.

2026-12-05: `build.sh` links `dockhost.exe` as a window program (`-mwindows`), so that no console window covers Orion's loading screen. The host writes its report to the file named by `MADEIRA_STEAM_HOST_LOG` as before.
