"""Cross-compiled shared native prefix build, metadata, and NDK runtime staging."""

import fcntl
import json
import os
import shutil
import subprocess
import sys
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

from android_media import (
    FFMPEG_LIBRARIES,
    FFMPEG_VERSION,
    ffmpeg_build,
    ffmpeg_contract,
)
from android_native_contract import (
    DEPENDENCY_CAPABILITY_FILES,
    NATIVE_DEPENDENCY_FILES,
    NATIVE_DEPS_SOURCE,
    NDK_TRIPLES,
    NativeDependencyRequest,
    dependency_digest,
    dependency_root,
    ndk_version,
    toolchain_arguments,
)

# A shared prefix no project asked for in this time goes when another one is built.
UNUSED_DAYS = 30


def ndk_cxx_shared_library(ndk: Path, abi: str) -> Path:
    """Return the C++ runtime library required by an Android native package."""
    triple = NDK_TRIPLES.get(abi)
    if triple is None:
        raise SystemExit(f"Android ABI has no NDK C++ runtime mapping: {abi}")
    prebuilt = ndk / "toolchains" / "llvm" / "prebuilt"
    roots = list(prebuilt.glob("*/sysroot/usr/lib"))
    if len(roots) != 1:
        raise SystemExit(
            f"expected one NDK LLVM sysroot under {prebuilt}, found {len(roots)}"
        )
    library = roots[0] / triple / "libc++_shared.so"
    if not library.is_file():
        raise SystemExit(f"NDK C++ runtime is missing: {library}")
    return library


def native_dependency_manifest(request: NativeDependencyRequest) -> Path:
    return request.prefix / "android-port-dependencies.json"


def native_dependency_cxx_runtime_path(prefix: Path, abi: str) -> Path:
    return prefix / "share/android-port/cxx" / abi / "libc++_shared.so"


def native_dependency_cxx_runtime(request: NativeDependencyRequest) -> Path:
    return native_dependency_cxx_runtime_path(request.prefix, request.abi)


def publish_dependency_manifest(request: NativeDependencyRequest) -> None:
    manifest = native_dependency_manifest(request)
    try:
        content = json.loads(manifest.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise SystemExit(
            f"Android dependency manifest is unreadable: {manifest}: {error}"
        ) from error
    content["ffmpeg"] = {
        "version": FFMPEG_VERSION,
        "contract": ffmpeg_contract(request).splitlines(),
        "libraries": list(FFMPEG_LIBRARIES),
    }
    content["capabilities"] = list(DEPENDENCY_CAPABILITY_FILES)
    content["inputs"] = _inputs(request)
    content["ndk"] = str(request.ndk)
    manifest.write_text(
        json.dumps(content, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )


def native_dependency_configure_command(
    request: NativeDependencyRequest, build_directory: Path
) -> list[str]:
    return [
        "cmake",
        "-S",
        str(NATIVE_DEPS_SOURCE),
        "-B",
        str(build_directory),
        "-G",
        "Ninja",
        *toolchain_arguments(request.ndk, request.abi, request.api),
        f"-DANDROID_PORT_DOWNLOADS={dependency_root() / 'downloads'}",
        "-DCMAKE_BUILD_TYPE=Release",
        "-DCMAKE_INSTALL_LIBDIR=lib",
        f"-DCMAKE_INSTALL_PREFIX={request.prefix}",
    ]


def stage_native_dependency_metadata(
    request: NativeDependencyRequest, build_directory: Path
) -> None:
    manifest = build_directory / "android-port-dependencies.json"
    if not manifest.is_file():
        raise SystemExit(f"Android dependency build omitted its manifest: {manifest}")
    java_source = (
        build_directory
        / "sources"
        / "sdl3"
        / "android-project"
        / "app"
        / "src"
        / "main"
        / "java"
    )
    if not java_source.is_dir():
        raise SystemExit(
            f"Android dependency build omitted SDL3 Java sources: {java_source}"
        )
    request.prefix.mkdir(parents=True, exist_ok=True)
    shutil.copy2(manifest, native_dependency_manifest(request))
    shutil.copytree(
        java_source,
        request.prefix / "share" / "android-port" / "sdl3-java",
        dirs_exist_ok=True,
    )
    android_project = java_source.parents[3]
    wrapper = request.prefix / "share/android-port/gradle-wrapper"
    for relative in ("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar"):
        source = android_project / relative
        if not source.is_file():
            raise SystemExit(
                f"SDL Android project omitted Gradle wrapper input: {source}"
            )
        destination = wrapper / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, destination)
    runtime = native_dependency_cxx_runtime(request)
    runtime.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(ndk_cxx_shared_library(request.ndk, request.abi), runtime)


def _inputs(request: NativeDependencyRequest) -> str:
    return dependency_digest(ndk_version(request.ndk), request.abi, request.api)


def native_dependencies_built(request: NativeDependencyRequest) -> bool:
    """Whether the prefix is whole and was built from exactly these inputs."""
    try:
        manifest = json.loads(
            native_dependency_manifest(request).read_text(encoding="utf-8")
        )
    except (OSError, json.JSONDecodeError):
        return False
    return manifest.get("inputs") == _inputs(request) and not _missing(request)


def _missing(request: NativeDependencyRequest) -> list[Path]:
    wanted = (
        *(request.prefix / relative for relative in NATIVE_DEPENDENCY_FILES),
        native_dependency_cxx_runtime(request),
    )
    return [path for path in wanted if not path.is_file()]


@contextmanager
def _building(prefix: Path) -> Iterator[None]:
    prefix.parent.mkdir(parents=True, exist_ok=True)
    with (prefix.parent / f"{prefix.name}.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def remove_unused_prefixes(used: Path) -> None:
    """Remove the shared prefixes beside `used` that no project asked for in UNUSED_DAYS."""
    if not used.is_relative_to(dependency_root()):
        return
    oldest = time.time() - UNUSED_DAYS * 86400
    for manifest in used.parent.glob("*-*/android-port-dependencies.json"):
        if manifest.parent != used and manifest.stat().st_mtime < oldest:
            print(
                f"Removing an Android dependency prefix no longer used: {manifest.parent}",
                file=sys.stderr,
            )
            shutil.rmtree(manifest.parent)
            (used.parent / f"{manifest.parent.name}.lock").unlink(missing_ok=True)


def build_native_dependencies(request: NativeDependencyRequest, jobs: int) -> int:
    """Build the prefix unless it already holds exactly this. Sources and objects go once it is whole."""
    toolchain = request.ndk / "build" / "cmake" / "android.toolchain.cmake"
    if not toolchain.is_file():
        raise SystemExit(f"Android NDK toolchain is missing: {toolchain}")
    if jobs <= 0:
        raise SystemExit("build-native-deps --jobs must be positive")
    with _building(request.prefix):
        if not native_dependencies_built(request):
            _build(request, jobs)
            remove_unused_prefixes(request.prefix)
        os.utime(native_dependency_manifest(request))
    print(f"Android dependency prefix: {request.prefix}")
    return 0


def _build(request: NativeDependencyRequest, jobs: int) -> None:
    # Only a prefix this tool made is emptied.
    if native_dependency_manifest(request).is_file():
        shutil.rmtree(request.prefix)
    work = request.prefix.with_name(f"{request.prefix.name}.work")
    if work.exists():
        shutil.rmtree(work)
    # Progress goes to standard error: a caller reads the prefix from standard output.
    subprocess.run(
        native_dependency_configure_command(request, work),
        check=True,
        stdout=sys.stderr,
    )
    subprocess.run(
        [
            "cmake",
            "--build",
            str(work),
            "--target",
            "android_port_native_dependencies",
            "--parallel",
            str(jobs),
        ],
        check=True,
        stdout=sys.stderr,
    )
    ffmpeg_build(request, jobs, dependency_root() / "downloads", work / "ffmpeg")
    stage_native_dependency_metadata(request, work)
    if missing := _missing(request):
        raise SystemExit(
            "Android dependency install omitted required artifacts:\n"
            + "\n".join(str(path) for path in missing)
        )
    publish_dependency_manifest(request)
    shutil.rmtree(work)
