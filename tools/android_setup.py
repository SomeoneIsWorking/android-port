"""Sets a game up on an Android device from the computer: installs the APK and hands the player's game files over, with nothing to tap.

The files go into the app's own folder on the shared storage, which adb may write and the app may read without a permission. The app's
half is `android_port/native/android_port/handed_files.h`; docs/remote-setup.md has the protocol for apps in another language.
"""

from __future__ import annotations

import re
import shlex
import subprocess
import time
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path, PurePosixPath

HANDED, ARRIVING, REFUSED = "handed", "handed.part", "handed.refused"
PACKAGE = re.compile(r"[A-Za-z]\w*(\.[A-Za-z]\w*)+")


@dataclass(frozen=True)
class SetupRequest:
    serial: str
    package: str
    # What the app looks for, and the file or folder here that it is.
    files: Mapping[str, Path] = field(default_factory=dict)
    apk: Path | None = None
    start: bool = False
    # How long the app may take to check and take the files.
    seconds: int = 60


def app_folder(package: str) -> PurePosixPath:
    if not PACKAGE.fullmatch(package):
        raise SystemExit(f"not an Android package name: {package!r}")
    return PurePosixPath("/sdcard/Android/data") / package / "files"


def checked_files(files: Mapping[str, Path]) -> None:
    for name, source in files.items():
        if not re.fullmatch(r"[\w.-]+", name, re.ASCII) or name in (".", ".."):
            raise SystemExit(f"the app's name for a file is one plain word: {name!r}")
        if not source.exists():
            raise SystemExit(f"no such file or folder: {source}")


class Device:
    def __init__(self, adb: str, serial: str) -> None:
        self.adb, self.serial = adb, serial

    def run(self, *words: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run([self.adb, "-s", self.serial, *words], capture_output=True, text=True, check=False)

    def do(self, *words: str) -> str:
        done = self.run(*words)
        if done.returncode:
            raise SystemExit(f"adb {' '.join(words[:2])}: {(done.stderr or done.stdout).strip()}")
        return done.stdout.strip()

    def has(self, path: PurePosixPath) -> bool:
        return self.run("shell", "test", "-e", str(path)).returncode == 0


def hand_over(device: Device, request: SetupRequest) -> None:
    """Puts the files beside the place the app looks at and moves them there in one step, so the app never meets half a file."""
    folder = app_folder(request.package)
    arriving = folder / ARRIVING
    device.do("shell", "rm", "-rf", str(arriving), str(folder / HANDED), str(folder / REFUSED))
    device.do("shell", "mkdir", "-p", str(arriving))
    for name, source in request.files.items():
        if source.is_dir():
            # adb may not make folders there while it pushes ("secure_mkdirs failed"), so they are made first.
            folders = [arriving / name] + [arriving / name / below.relative_to(source).as_posix() for below in sorted(source.rglob("*")) if below.is_dir()]
            for some in range(0, len(folders), 100):
                device.do("shell", "mkdir", "-p", *(shlex.quote(str(path)) for path in folders[some : some + 100]))
            device.do("push", f"{source}/.", str(arriving / name))
        else:
            device.do("push", str(source), str(arriving / name))
    # What adb makes there belongs to adb: without this the app cannot look into the folder, nor empty it.
    device.do("shell", "chmod", "-R", "a+rwX", str(arriving))
    device.do("shell", "mv", str(arriving), str(folder / HANDED))


def start_and_check(device: Device, request: SetupRequest) -> str:
    """Opens the app until it has answered, and closes it again."""
    folder = app_folder(request.package)
    # Not `monkey`: it leaves the device's auto-rotate switched on.
    found = device.do("shell", "cmd", "package", "resolve-activity", "--brief", "-c", "android.intent.category.LAUNCHER", request.package)
    activity = (found.split() or [""])[-1]
    if "/" not in activity:
        raise SystemExit(f"{request.package} has no screen to open: {found}")
    device.do("shell", "am", "start", "-n", shlex.quote(activity))
    try:
        for _ in range(request.seconds):
            time.sleep(1)
            if device.has(folder / REFUSED):
                raise SystemExit("the app refused the files: " + device.do("shell", "cat", str(folder / REFUSED)))
            if not device.has(folder / HANDED):
                return "the app took the files"
        raise SystemExit("the files are still there: the app holds a game already, or does not look for handed files")
    finally:
        device.run("shell", "am", "force-stop", request.package)


def set_up(request: SetupRequest, adb: str) -> str:
    app_folder(request.package)
    checked_files(request.files)
    device = Device(adb, request.serial)
    # Installing over a running game closes it, and what its player has not saved is gone.
    if device.run("shell", "pidof", request.package).stdout.strip():
        shown = device.do("shell", "dumpsys", "activity", "activities")
        if re.search(rf"ResumedActivity.*\b{re.escape(request.package)}/", shown):
            raise SystemExit("someone is in this app on the device now; nothing was changed")
    if request.apk:
        device.do("install", "-r", str(request.apk))
    if not request.files:
        return "installed"
    hand_over(device, request)
    if request.start:
        return start_and_check(device, request)
    return "the files wait for the app's next start"
