# Setting a game up from the computer

An agent sets a game up on a phone or tablet, game files included, with nobody touching its screen:

```sh
uv run --frozen python tools/android_port.py set-up --serial SERIAL --package io.github.someoneisworking.game \
  --apk game.apk --file disc.iso="/path/to/the player's copy.iso" --start
```

`--file NAME=PATH` gives a file or a whole folder under the name the app looks for; repeat it for several. Without `--start` the app takes
the files the next time the player opens it. `--start` opens it, waits for its answer (`--seconds`, 60) and closes it: it shows on the
screen for that time, so not while someone uses the device. A shared device's lock is held round the command as for any other. The command
refuses when the app is open in front.

## What the two sides agree on

Everything lies in the app's own folder on the shared storage, `/sdcard/Android/data/<package>/files/`
(`getExternalFilesDir(null)`, `SDL_GetAndroidExternalStoragePath()`). adb may write there and the app needs no permission.

| name | written by | meaning |
|---|---|---|
| `handed.part/` | computer | files on their way; the app leaves it alone |
| `handed/` | computer, by renaming `handed.part` | everything has arrived |
| `handed/` gone | app | it took the files and has its game |
| `handed.refused` | app | the reason it did not, as text; `handed/` stays |

The app looks when it starts **and has no game yet**, checks the files with the same rules as its set-up screen, and shows a refusal there.
What adb makes there belongs to adb, so the tool opens `handed/` to everybody (`chmod -R a+rwX`); by hand, do the same.
A game it already holds is left alone; saves are never touched.
Once it has taken the files, the app goes on with its own set-up by itself, without a press: nobody is there to give one.

Seen on the Huawei tablet (2026-12-25):

- A pushed file stays owned by `shell`, open to everybody; the app reads and renames it without trouble.
- adb cannot move an app's folder out of `Android/data`: `mv` copies it and then fails to delete the original. Look at the copy before
  uninstalling the app it came from.

A C++ app includes `android_port/native/android_port/handed_files.h`. `take` renames within the shared storage, so a game of several GB is
held once when the app reads it from there; into private storage it is a copy, fit for small files.

First used by FFA (Lua, its own half of the protocol). Tried on a fresh install on a Huawei tablet, 2026-12-25: a wrong file refused with
its reason, the right one taken, an update that keeps the game, no change while the app is open, and a folder of 1 GB handed over. The C++
header has since run there in X-Men Legends II (a folder of 2.2 GB, renamed) and in Zelda 3D (files of 512 MB and 1 GB).
