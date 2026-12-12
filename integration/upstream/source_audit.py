#!/usr/bin/env python3
"""Source-only audit: default offline validation; explicit fresh-destination reproduction.
Never launches upstream binaries, submodules, builds, installers, services, or clients.
Python 3.9+ and Git are the only requirements. No third-party Python packages.
"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
SPECS = [
    ("Sunshine", "https://github.com/LizardByte/Sunshine.git", "3ced505895a5ed9304e46915d419c51670dc403a", "LICENSE", "GPL-3.0-only", None),
    ("MoonlightQt", "https://github.com/moonlight-stream/moonlight-qt.git", "cd84021db2e90466214fe25859ccdaca91dafc58", "LICENSE", "GPL-3.0 (root license text)", None),
    ("MoonlightiOS", "https://github.com/moonlight-stream/moonlight-ios.git", "02dc9780496eeeac6d01c8bbdccb8b6fe71ef28a", "LICENSE.txt", "GPL-3.0 (root license text)", "App Store Distribution Exception, LICENSE.txt:676-682"),
    ("CommonC", "https://github.com/moonlight-stream/moonlight-common-c.git", "81cdfa05e980a706c86f153889ac557eff8be814", "LICENSE.txt", "GPL-3.0 (root license text)", "App Store Distribution Exception, LICENSE.txt:676-682"),
    ("VDD", "https://github.com/VirtualDrivers/Virtual-Display-Driver.git", "dc71c439285e29959c10c7597387a713bebdb42d", "LICENSE", "MIT", None),
]
# Files read with native repository tools. Hashes bind all line citations to raw checkout bytes.
EVIDENCE = {
    "Sunshine": ["LICENSE", "NOTICE", "CMakeLists.txt", "docs/legal.md", "docs/building.md", "src/main.cpp", "src/config.cpp", "src/logging.cpp", "src/entry_handler.cpp", "src/httpcommon.cpp", "src/confighttp.cpp", "src/nvhttp.cpp", "src/network.cpp", "src/rtsp.cpp", "src/rtsp.h", "src/stream.cpp", "src/audio.cpp", "src/video.cpp", "src/process.cpp", "src/platform/windows/misc.cpp", "src/platform/windows/publish.cpp", "src/platform/windows/nvprefs/nvprefs_interface.cpp", "src/platform/windows/nvprefs/driver_settings.cpp", "src_assets/windows/assets/apps.json", "src/platform/windows/display_base.cpp"],
    "MoonlightQt": ["LICENSE", "README.md", ".gitmodules", "moonlight-common-c/moonlight-common-c.pro"],
    "MoonlightiOS": ["LICENSE.txt", "README.md", ".gitmodules", ".github/workflows/ci.yml", "Moonlight.xcodeproj/project.pbxproj"],
    "CommonC": ["LICENSE.txt", "README.md", "CMakeLists.txt", ".gitmodules", "src/Limelight.h"],
    "VDD": ["LICENSE", "README.md", ".gitmodules", ".github/workflows/ci-validation.yml", "Virtual Display Driver (HDR)/MttVDD/Driver.cpp", "Virtual Display Driver (HDR)/MttVDD/MttVDD.vcxproj", "Virtual Display Driver (HDR)/MttVDD/MttVDD.inf"],
}


SUPPLEMENTARY_EVIDENCE = {
    "SimpleWebServer": {
        "purpose": "Verify response-send completion boundary for separately owned managed shutdown patch",
        "source": "https://github.com/LizardByte-infrastructure/Simple-Web-Server",
        "commit": "546895a93a29062bb178367b46c7afb72da9881e",
        "sunshinePinEvidence": "Sunshine@3ced505895a5ed9304e46915d419c51670dc403a package-lock.cmake:110-118",
        "license": "MIT; Copyright (c) 2014-2020 Ole Christian Eidheim",
        "files": {
            "Simple-Web-Server-546895a-server_http.hpp": "60381deda39ba9c9aa5b7d5b864b7e73370b3e0699b4fe0fafb43402efe37795",
            "Simple-Web-Server-546895a-LICENSE": "5afa89bf6dbbe8a88b50235dc786d047a7f8c8d4142c9981197cdfa53c76bbf5"
        },
        "fetchUrls": [
            "https://raw.githubusercontent.com/LizardByte-infrastructure/Simple-Web-Server/546895a93a29062bb178367b46c7afb72da9881e/server_http.hpp",
            "https://raw.githubusercontent.com/LizardByte-infrastructure/Simple-Web-Server/546895a93a29062bb178367b46c7afb72da9881e/LICENSE"
        ],
        "sourceOnly": True, "executed": False
    }
}

BUILD_PREREQUISITES = {
    "Sunshine": {
        "cmakeSourceMinimum": "3.24", "cmakeDocumentedRequirement": ">3.25", "language": "C++23",
        "windowsToolchains": ["MSYS2 UCRT64", "MSYS2 CLANGARM64"],
        "dependencies": ["Boost >=1.89 or locked CPM fallback", "cppwinrt", "curl", "OpenSSL", "Opus", "miniupnpc", "oneVPL", "Qt6 static by default", "native Node.js for Web UI", "remaining gitlinks and CPM-locked sources"],
        "evidence": ["CMakeLists.txt:1-32", "docs/building.md:1-38,180-236"], "buildAttempted": False
    },
    "MoonlightQt": {
        "windows": ["Qt >=6.11 SDK", "Visual Studio 2026 MSVC; MinGW unsupported"],
        "macos": ["Qt >=6.11 SDK", "Xcode >=15"],
        "linux": ["Qt6 recommended or Qt >=5.12", "GCC/Clang", "FFmpeg >=4.0", "SDL2", "Opus", "OpenSSL", "Expat", "platform graphics libraries"],
        "dependencySetupNotRun": ["setup-deps.ps1", "setup-deps.py", "recursive submodules"],
        "evidence": ["README.md:43-103", "moonlight-common-c/moonlight-common-c.pro:35-95"], "buildAttempted": False
    },
    "MoonlightiOS": {
        "host": "macOS with Xcode and iOS/tvOS SDK; not buildable here on Windows",
        "exactMinimumXcodeVersion": None, "iosMainTargetDeployment": "15.0", "tvTargetDeployment": "SDK recommended",
        "dependencies": ["client-pinned CommonC gitlink and its nested dependencies", "X1Kit gitlink", "bundled platform library provenance review"],
        "deviceSigning": "local Apple signing team and unique bundle ID needed; no credentials requested",
        "evidence": ["README.md:13-24", ".github/workflows/ci.yml:17-45", "Moonlight.xcodeproj/project.pbxproj:1135-1193"], "buildAttempted": False
    },
    "CommonC": {
        "cmake": "3.1...4.0", "language": "C11",
        "dependencies": ["exact bundled ENet gitlink", "nanors gitlink", "OpenSSL >=1.0.2 or explicit MbedTLS", "Expat"],
        "evidence": ["CMakeLists.txt:2-75", "README.md:9"], "buildAttempted": False
    },
    "VDD": {
        "host": "Windows", "toolchain": "Visual Studio 2026 C++ with matching Windows 28000 SDK and WDK",
        "dependencies": ["pinned Windows-Driver-Frameworks headers gitlink"],
        "declaredRuntimeOs": "Windows 10/11", "exactMinimumRuntimeBuild": None, "hdrMinimum": "Windows 11 23H2 (README statement)",
        "releaseSigningSource": "SignPath release-signing workflow plus catalog membership verification; no actual package verified",
        "evidence": ["README.md:13-35,111-133", ".github/workflows/ci-validation.yml:217-255", "Virtual Display Driver (HDR)/MttVDD/MttVDD.inf:5-51"], "buildAttempted": False
    }
}


def git(path, *args):
    # No shell; no prompts, credential helpers, hooks, recursive submodules, or LFS smudge.
    env = dict(os.environ, GIT_TERMINAL_PROMPT="0", GIT_OPTIONAL_LOCKS="0", GIT_LFS_SKIP_SMUDGE="1",
               GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
    argv = ["git", "-c", "credential.helper=", "-c", "core.hooksPath=" + os.devnull,
            "-c", "submodule.recurse=false"]
    if path is not None:
        argv += ["-C", str(path)]
    proc = subprocess.run(argv + list(args), text=True, encoding="utf-8", errors="strict", env=env,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=240)
    if proc.returncode:
        raise RuntimeError("git " + " ".join(args[:3]) + ": " + proc.stderr.strip())
    return proc.stdout.strip()


def raw_evidence(path):
    raw = path.read_bytes()
    encoding = "utf-16" if raw.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
    return {"sha256": hashlib.sha256(raw).hexdigest(), "bytes": len(raw),
            "encoding": encoding, "lineCount": len(raw.decode(encoding).splitlines())}


def gitlinks(path):
    rows = []
    for line in git(path, "ls-tree", "-r", "HEAD").splitlines():
        if line.startswith("160000 commit "):
            prefix, name = line.split("\t", 1)
            rows.append({"path": name, "commit": prefix.split()[2], "initialized": (path / name / ".git").exists()})
    return rows


def existing_identity(path, url, commit):
    if not (path / ".git").is_dir() or path.is_symlink():
        raise RuntimeError("Expected an ordinary independent clone: " + str(path))
    if git(path, "remote", "get-url", "origin") != url:
        raise RuntimeError("Unexpected origin; existing clone was not changed: " + str(path))
    if git(path, "rev-parse", "HEAD") != commit:
        raise RuntimeError("Commit mismatch; existing clone was not changed: " + str(path))
    if git(path, "rev-parse", "--is-shallow-repository") != "true":
        raise RuntimeError("Expected shallow clone: " + str(path))
    if git(path, "status", "--porcelain", "--untracked-files=all"):
        raise RuntimeError("Mirror is not clean; no repair attempted: " + str(path))
    links = gitlinks(path)
    if any(x["initialized"] for x in links):
        raise RuntimeError("Submodule initialized; source-only baseline violated: " + str(path))
    return links


def capture(mirror_root, lock_path):
    if lock_path.exists():
        raise RuntimeError("Refusing to replace existing lock")
    rows = []
    for name, url, commit, license_file, license_name, exception in SPECS:
        path = mirror_root / name
        links = existing_identity(path, url, commit)
        rows.append({"id": name, "url": url, "path": str(path.relative_to(ROOT)).replace("\\", "/"),
                     "baseline": "observed-default-HEAD-analysis-only", "stableReleaseSelected": False,
                     "observedBranch": git(path, "branch", "--show-current"), "commit": commit,
                     "commitDate": git(path, "log", "-1", "--format=%cI"), "shallow": True,
                     "submodulesInitialized": False, "gitlinks": links,
                     "license": {"declared": license_name, "file": license_file, "exception": exception,
                                 "noticeFiles": ["NOTICE"] if name == "Sunshine" else [],
                                 "dependencyLicenseClosureComplete": False},
                     "evidence": {p: raw_evidence(path / p) for p in EVIDENCE[name]}})
    lock = {"schemaVersion": 1, "capturedAtUtc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "purpose": "P0 first-fusion source audit; not release/binary/runtime certification",
            "constraints": {"productSkeleton": "current Java repository", "tailscale": "existing reuse read-only; no SDK/config/service changes",
                            "excluded": ["RustDesk", "proprietary UU driver"], "executedUpstreamCode": False,
                            "built": False, "installed": False, "hostConfigOrSecretsInspected": False,
                            "sourceOnlyMeaning": "Git source snapshots only; upstream tracked archives/executables may exist inert; never executed or distributed"},
            "launchGates": {"automaticVersionProbe": "forbidden: config and log side effects",
                            "normalStartup": "blocked: capture probe, NVIDIA shared profile/undo, mDNS",
                            "audioCaptureDisable": "stream_audio=disabled (source proven; runtime untested)",
                            "productionTailnet": "blocked pending independent admin bind and startup isolation design"},
            "supplementaryEvidence": SUPPLEMENTARY_EVIDENCE,
            "buildPrerequisites": BUILD_PREREQUISITES,
            "commonCCompatibility": {"MoonlightQt": "81cdfa05e980a706c86f153889ac557eff8be814", "MoonlightiOS": "f900dd4767759c7b9d0e93bcea666b55c69ea62f",
                                     "standaloneMatchesQt": True, "standaloneMatchesIOS": False, "compatibilityTested": False},
            "sources": rows}
    with lock_path.open("x", encoding="utf-8", newline="\n") as output:
        json.dump(lock, output, ensure_ascii=False, indent=2)
        output.write("\n")
    # Native UTF-8 reader cannot decode this upstream UTF-16 INF. Keep mirror untouched.
    inf = mirror_root / "VDD" / "Virtual Display Driver (HDR)/MttVDD/MttVDD.inf"
    with (HERE / "VDD-MttVDD.inf.utf8.txt").open("x", encoding="utf-8", newline="\n") as output:
        output.write(inf.read_bytes().decode("utf-16"))


def reproduce(lock, destination):
    # Even an existing empty directory is not overwritten; validation is a separate mode.
    if destination.exists() or destination.is_symlink():
        raise RuntimeError("Fresh reproduction root must NOT exist; nothing changed")
    destination.mkdir(parents=True)
    failures = []
    for row in lock["sources"]:
        path = destination / row["id"]
        try:
            # Clone no-checkout default branch; fetch only locked object if HEAD moved.
            git(None, "clone", "--depth", "1", "--no-recurse-submodules", "--no-checkout", row["url"], str(path))
            try:
                git(path, "cat-file", "-e", row["commit"] + "^{commit}")
            except RuntimeError:
                git(path, "fetch", "--depth", "1", "origin", row["commit"])
            git(path, "-c", "core.autocrlf=false", "checkout", "--detach", row["commit"])
        except (RuntimeError, subprocess.TimeoutExpired) as exc:
            failures.append({"source": row["id"], "error": str(exc), "partialCloneRetained": path.exists()})
    if failures:
        raise RuntimeError(json.dumps({"networkOrCheckoutFailures": failures}, ensure_ascii=False))


def validate(lock, mirror_root):
    results = []
    for row in lock["sources"]:
        try:
            path = mirror_root / row["id"]
            links = existing_identity(path, row["url"], row["commit"])
            if links != row["gitlinks"]:
                raise RuntimeError("Gitlink pin mismatch")
            for name, expected in row["evidence"].items():
                if raw_evidence(path / name) != expected:
                    raise RuntimeError("Raw evidence mismatch: " + name)
            results.append({"source": row["id"], "status": "PASS", "commit": row["commit"],
                            "evidenceFiles": len(row["evidence"]), "uninitializedGitlinks": len(links)})
        except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
            results.append({"source": row["id"], "status": "FAIL", "error": str(exc)})
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mirror-root", type=Path, default=ROOT / "tools/upstream-readonly")
    parser.add_argument("--lock", type=Path, default=HERE / "upstream-lock.json")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--capture-lock", action="store_true", help="one-time capture; refuses existing lock")
    mode.add_argument("--reproduce", type=Path, metavar="NEW_ROOT", help="explicit network; NEW_ROOT must not exist")
    parser.add_argument("--report", type=Path, help="save validation JSON; refuses existing file")
    args = parser.parse_args()
    if args.report and args.report.exists():
        parser.error("report exists; choose a new output path")
    if args.capture_lock:
        capture(args.mirror_root.resolve(), args.lock.resolve())
    lock = json.loads(args.lock.read_text(encoding="utf-8"))
    if [(r["id"], r["url"], r["commit"]) for r in lock["sources"]] != [(s[0], s[1], s[2]) for s in SPECS]:
        raise RuntimeError("Unexpected source allowlist/pins in lock")
    if lock.get("buildPrerequisites") != BUILD_PREREQUISITES:
        raise RuntimeError("Build prerequisite contract differs from audited baseline")
    if lock.get("supplementaryEvidence") != SUPPLEMENTARY_EVIDENCE:
        raise RuntimeError("Supplemental evidence manifest differs from audited dependency pin")
    for dependency in SUPPLEMENTARY_EVIDENCE.values():
        for name, expected_hash in dependency["files"].items():
            if raw_evidence(HERE / name)["sha256"] != expected_hash:
                raise RuntimeError("Supplemental evidence hash mismatch: " + name)
    mirror_root = args.mirror_root.resolve()
    if args.reproduce:
        mirror_root = args.reproduce.resolve()
        reproduce(lock, mirror_root)
    results = validate(lock, mirror_root)
    report = {"schemaVersion": 1, "mode": "static-source-only", "networkRequested": bool(args.reproduce),
              "upstreamExecuted": False, "runtimeCompatibilityTested": False, "results": results,
              "passed": all(r["status"] == "PASS" for r in results)}
    text = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    print(text, end="")
    if args.report:
        with args.report.open("x", encoding="utf-8", newline="\n") as output:
            output.write(text)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as error:
        print(json.dumps({"passed": False, "error": str(error)}, ensure_ascii=False), file=sys.stderr)
        sys.exit(1)
