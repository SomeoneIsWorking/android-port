"""The set-up from the computer: a stand-in for adb plays the device in a folder, and the app's C++ half runs on this computer."""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
import android_setup
from android_setup import SetupRequest, set_up

PACKAGE = "io.github.someoneisworking.game"

# The device: paths under /sdcard lie in $DEVICE, `am start` is the app's start and runs $APP, and dumpsys says who is in front.
ADB = """#!/bin/sh
shift 2
echo "$1 $2" >> "$DEVICE/log"
here() { printf '%s' "$1" | sed "s#^/sdcard#$DEVICE/sdcard#"; }
case $1 in
install) exit 0 ;;
push)
  if [ -d "$2" ]; then
    find "$2" -type d -printf '%P\\n' | while read -r d; do [ -d "$(here "$3")/$d" ] || touch "$DEVICE/failed"; done
    [ ! -e "$DEVICE/failed" ] || { echo secure_mkdirs failed >&2; exit 1; }
  fi
  cp -r "$2" "$(here "$3")" ;;
shell)
  shift; command=$1; shift
  case $command in
  pidof) [ -e "$DEVICE/front" ] && echo 12 ;;
  dumpsys) cat "$DEVICE/front" ;;
  cmd) for word; do last=$word; done; printf 'priority=0\\n%s/.Main\\n' "$last" ;;
  am) [ "$1" = start ] || exit 0; set -- am "${3%%/*}"; [ -z "$APP" ] || "$APP" "$DEVICE/sdcard/Android/data/$2/files" "$DEVICE/private" ;;
  *) line=$command; for word; do line="$line $(printf '%s' "$word" | sed "s#/sdcard#$DEVICE/sdcard#")"; done; umask 007; sh -c "$line" ;;
  esac ;;
esac
"""

APP = """
#include "android_port/handed_files.h"
#include <iostream>
#include <iterator>
int main(int, char **argv) {
  android_port::HandedFiles handed(argv[1]);
  if (!handed.waiting()) return 0;
  std::ifstream file(handed.folder() / "game.bin", std::ios::binary);
  const std::string bytes((std::istreambuf_iterator<char>(file)), {});
  if (bytes != "the game") { handed.refuse("not the game"); return 0; }
  std::string reason;
  if (!handed.take("game.bin", std::filesystem::path(argv[2]) / "kept/game.bin", reason)
      || !handed.take("folder", std::filesystem::path(argv[1]) / "game/folder", reason) || !handed.done()) {
    std::cerr << reason; return 1;
  }
}
"""


def refused(request: SetupRequest, adb: Path) -> str:
    try:
        set_up(request, str(adb))
    except SystemExit as error:
        return str(error)
    raise AssertionError("the set-up should have been refused")


def main() -> int:
    android_setup.time.sleep = lambda _: None
    with tempfile.TemporaryDirectory() as temporary:
        root = Path(temporary)
        adb, app, device = root / "adb", root / "app", root / "device"
        adb.write_text(ADB, encoding="utf-8")
        adb.chmod(0o755)
        device.mkdir()
        os.environ["DEVICE"] = str(device)
        compiler = os.environ.get("CXX") or shutil.which("clang++") or shutil.which("g++")
        assert compiler, "a C++ compiler is needed for the app's half"
        (root / "app.cpp").write_text(APP, encoding="utf-8")
        subprocess.run([compiler, "-std=c++17", "-Wall", "-Wextra", "-Werror", "-I", str(ROOT / "android_port/native"),
                        str(root / "app.cpp"), "-o", str(app)], check=True)
        good, bad, folder = root / "the player's copy.bin", root / "bad.bin", root / "data"
        good.write_text("the game", encoding="utf-8")
        bad.write_text("another", encoding="utf-8")
        folder.mkdir()
        (folder / "level 1.dat").write_text("one", encoding="utf-8")
        (folder / "more maps").mkdir()
        (folder / "more maps/two.dat").write_text("two", encoding="utf-8")
        files = device / "sdcard/Android/data" / PACKAGE / "files"

        # Left for the next start.
        os.environ["APP"] = str(app)
        whole = SetupRequest("tablet", PACKAGE, {"game.bin": good, "folder": folder}, apk=root / "game.apk")
        assert "next start" in set_up(whole, str(adb))
        assert (files / "handed").stat().st_mode & 0o007 == 0o007, "the app may look into the folder and empty it"
        assert (files / "handed/game.bin").read_text() == "the game" and not (files / "handed.part").exists()

        # Refused with the app's reason, and the files stay.
        wrong = SetupRequest("tablet", PACKAGE, {"game.bin": bad}, start=True, seconds=2)
        assert "not the game" in refused(wrong, adb) and (files / "handed/game.bin").exists()

        # Taken: the file into private storage, the folder kept where it lay.
        assert "took" in set_up(SetupRequest("tablet", PACKAGE, whole.files, start=True, seconds=2), str(adb))
        assert (device / "private/kept/game.bin").read_text() == "the game"
        assert (files / "game/folder/level 1.dat").read_text() == "one"
        assert (files / "game/folder/more maps/two.dat").read_text() == "two"
        assert not (files / "handed").exists() and not (files / "handed.refused").exists()

        # An app that has its game, or knows nothing of this, does not answer.
        os.environ["APP"] = ""
        assert "still there" in refused(SetupRequest("tablet", PACKAGE, whole.files, start=True, seconds=2), adb)

        # Nothing is changed under someone's hands, nor for a name that is no name.
        (device / "front").write_text(f"  topResumedActivity=ActivityRecord{{1 u0 {PACKAGE}/.Game t1}}\n", encoding="utf-8")
        (device / "log").unlink()
        assert "someone is in this app" in refused(whole, adb) and "install" not in (device / "log").read_text()
        (device / "front").unlink()
        assert "package name" in refused(SetupRequest("tablet", "../x", {"game.bin": good}), adb)
        assert "plain word" in refused(SetupRequest("tablet", PACKAGE, {"../x": good}), adb)
        assert "no such file" in refused(SetupRequest("tablet", PACKAGE, {"x": root / "none"}), adb)
    print("android-port: set-up from the computer passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
