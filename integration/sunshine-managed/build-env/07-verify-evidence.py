"""Read-only evidence for the archived r2 and the current staged Sunshine candidate."""
import hashlib, json, subprocess, sys
import os
from pathlib import Path

DEV = Path(os.environ.get("JRC_TOOLS_DIR") or Path(os.environ.get("LOCALAPPDATA", Path.home())) / "giantsRemote-build")

ROOT = Path(__file__).resolve().parents[3]
R2_STAGE = ROOT / 'tools' / 'sunshine-jrc-stage'
CURRENT_STAGE = ROOT / 'tools' / 'sunshine-jrc-stage-next'
SRC = ROOT / 'tools' / 'sunshine-build-src'
PIN = '3ced505895a5ed9304e46915d419c51670dc403a'
P1 = ROOT / 'integration/sunshine-managed/patches/0001-jrc-managed-mode.patch'
P2 = ROOT / 'integration/sunshine-managed/patches/0002-build-skip-wix-without-dotnet-sdk.patch'
P3 = ROOT / 'integration/sunshine-managed/patches/0003-fail-closed-launch.patch'
P4 = ROOT / 'integration/sunshine-managed/patches/0004-require-effective-managed-mode.patch'
INSTANCES = (DEV / 'sunshine-instances')
R2_EXE = '56176e0738e667584bbe6ab42b8a05ff1c84759148076fb919716e05b13234da'
CURRENT_EXE = 'cea4c70506571d9ee17c8f9384129fcb71cec6853fcf73ba58653c7ec82de2f6'
MANAGED_SHA = 'c555bfb4e2bc5379dcfbcde45890777dba7127e70556135ce7fe1abba8e048b9'
CURRENT_GUARD_SHA = '45cc41f58e7e331cb88e683a7813669f7b44e706ee5ac3464c5d6db090916da6'
EFFECTIVE_MODE_SHA = 'd9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2'
ok = 0

def check(cond, label):
    global ok
    print(('PASS ' if cond else 'FAIL ') + label)
    if not cond:
        sys.exit(1)
    ok += 1

def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()

def git(*args):
    return subprocess.run(['git', '-C', str(SRC), *args], capture_output=True, text=True).stdout.strip()

# 1. user decision recorded
readme = (ROOT / 'design/connection-prototype/README.md').read_text(encoding='utf-8')
check('A「工作台」方向' in readme, 'workbench prototype is documented')

# 2. toolchain present at the recorded user-level locations, nothing on the system PATH
tools = json.loads((ROOT / 'integration/sunshine-managed/build-env/tools-manifest.json').read_text(encoding='utf-8-sig'))
check((DEV / 'msys64/ucrt64/bin/gcc.exe').is_file(), 'MSYS2 UCRT64 gcc installed')
check((DEV / 'msys64/ucrt64/qt6-static/lib/cmake/Qt6/Qt6Config.cmake').is_file(), 'static Qt present')
check((DEV / 'node-v24.24.0-win-x64/node.exe').is_file() and tools['node']['version'] == 'v24.24.0', 'native Node v24.24.0 present')
check(sha((DEV / '_downloads/msys2-base-x86_64-20261120.tar.xz')) == tools['msys2']['sha256'], 'MSYS2 archive still matches the official SHA-256')
check(sha((DEV / '_downloads/node-v24.24.0-win-x64.zip')) == tools['node']['sha256'], 'Node archive still matches the official SHA-256')
check(tools['systemPathModified'] is False, 'no system PATH change recorded')

# 3. source identity: pinned commit, exactly the reviewed patches, submodules at audited commits
check(git('rev-parse', 'HEAD') == PIN, 'source tree is at the pinned commit')
check(sha(P1) == MANAGED_SHA, 'patch 0001 hash')
check(sha(P2) == '0722f2bb863ce911d9e05bbf2cd56e931429b4494aee37f1078b32cebbef8f05', 'patch 0002 hash')
check(sha(P3) == CURRENT_GUARD_SHA, 'current patch 0003 hash')
check(sha(P4) == EFFECTIVE_MODE_SHA, 'patch 0004 hash')
main = (SRC / 'src/main.cpp').read_text(encoding='utf-8')
header = (SRC / 'src/jrc_launch_gate.hpp').read_text(encoding='utf-8')
config = (SRC / 'src/config.cpp').read_text(encoding='utf-8')
check('jrc::decide_launch(argc, argv)' in main and 'inline launch_decision decide_launch' in header
      and 'effective jrc_managed_mode must be enabled' in config, 'both launch checks are present in the patched source')
changed = sorted(line.split(None, 1)[1] for line in git('status', '--porcelain', '--untracked-files=no').splitlines())
expected = sorted(['cmake/packaging/windows_wix.cmake', 'src/config.cpp', 'src/config.h', 'src/confighttp.cpp', 'src/entry_handler.cpp',
                   'src/main.cpp', 'src/platform/windows/misc.cpp', 'src/platform/windows/nvprefs/nvprefs_interface.cpp', 'src/process.cpp'])
check(changed == expected, 'exactly the 8 managed files + 1 cmake file are modified')
subs = dict((row.split()[1], row.split()[0]) for row in git('submodule', 'status', '--recursive').splitlines())
check(subs.get('third-party/lizardbyte-common') == 'f9d91e1d29b7473f58e43acde4579da4e56c4abe'
      and subs.get('third-party/dockle') == '13ef435901c2db762dc859a66272fe3460385c20'
      and subs.get('packaging/linux/flatpak/deps/flatpak-builder-tools') == '9d86d336a39b9af38b86f114b6ce5820fe260f91', 'submodules at the audited commits')

# 4. Check each artifact against its own independent runtime and patch pins.
def verify_runtime(stage, exe_sha, runtime_sha, patches):
    label = stage.name
    manifest = json.loads((stage / 'jrc-managed-build.json').read_text(encoding='utf-8'))
    check(manifest['schema'] == 1 and manifest['integrationProtocol'] == 1 and manifest['sourceCommit'] == PIN
          and manifest['managedPatchId'] == 'jrc-managed-v1' and manifest['managedPatchSha256'] == MANAGED_SHA,
          f'{label}: pinned schema, protocol and source')
    names = [entry['path'] for entry in manifest['files']]
    on_disk = sorted(p.relative_to(stage).as_posix() for p in stage.rglob('*')
                     if p.is_file() and p.name != 'jrc-managed-build.json')
    check(len(set(n.lower() for n in names)) == 117 and sorted(names) == on_disk
          and {'sunshine.exe', 'zlib1.dll'}.issubset(names), f'{label}: 117 unique runtime files match disk')
    check(not any(n.startswith(('config/', 'tools/', 'scripts/')) for n in names)
          and all(not (stage / n).is_symlink() for n in names)
          and not (stage / 'config').exists() and not (stage / 'jrc-instance.json').exists(),
          f'{label}: fresh runtime without links or installer/config files')
    inventory = {}
    for entry in manifest['files']:
        path = stage / entry['path']
        measured = sha(path)
        check_entry = measured == entry['sha256'] and path.stat().st_size == entry['bytes']
        if not check_entry:
            check(False, f'{label}: hash or size differs for {entry["path"]}')
        inventory[entry['path']] = measured
    fingerprint = hashlib.sha256(''.join(f'{name}\t{inventory[name]}\n' for name in sorted(inventory)).encode()).hexdigest()
    check(fingerprint == runtime_sha and inventory['sunshine.exe'] == manifest['sunshineExeSha256'] == exe_sha,
          f'{label}: file hashes match the independent runtime pin')
    check(manifest.get('runtimePatches') == patches and manifest.get('failClosedPatchSha256') == patches[1]['sha256'],
          f'{label}: exact runtime patch chain')
    image = (stage / 'sunshine.exe').read_bytes()
    check(b'refusing to start (' in image and b'"refusesUnmanagedLaunch":true' in image
          and '受控'.encode('utf-16-le') in image, f'{label}: launch gate compiled into sunshine.exe')
    if stage == CURRENT_STAGE:
        check(b'effective jrc_managed_mode must be enabled' in image, f'{label}: effective-mode check compiled in')

managed = {'id': 'jrc-managed-v1', 'sha256': MANAGED_SHA}
guard = 'jrc-fail-closed-v1'
verify_runtime(R2_STAGE, R2_EXE, 'c4f45ada9a3f8ee522e900c8c6cf9efa3e0b41e89f09f258ada1dfc86489f64a',
               [managed, {'id': guard, 'sha256': 'bf36a271c70817a800a11d808cfbe5e70e14c620cba8d67e8c18fa37d8927063'}])
verify_runtime(CURRENT_STAGE, CURRENT_EXE, '2aad46d4948eff594439a2f293028557badf2b99830345fb24fe116abf8825c2',
               [managed, {'id': guard, 'sha256': CURRENT_GUARD_SHA},
                {'id': 'jrc-effective-managed-mode-v1', 'sha256': EFFECTIVE_MODE_SHA}])
unknown = [p for p in INSTANCES.rglob('sunshine.exe') if sha(p) not in {R2_EXE, CURRENT_EXE}] if INSTANCES.exists() else []
check(not unknown, f'only reviewed sunshine.exe files found under {INSTANCES}')
check(not Path('F:/f').exists(), 'misplaced F:\\f tree is gone')

# 5. released packages untouched
released = {
    'dist/video-profiles-preview-r1/JavaRemote.zip': '13cd054564d004cb6f3bbdcc0e6607b9b995c9b94637362998d4f80057e1bbf7',
    'dist/hd-desktop-preview/JavaRemote.zip': 'bb4687e95db44304c79e9c11f8aa711d0db26d4ddde7f33c0e4dd412550e77c5',
    'dist/native-video-preview/JavaRemote.zip': '079476f03c3223d443e80a9507773f7deb34d8b4e2493add9d985d32643127c5',
    'dist/webrtc-tailnet-preview/JavaRemote.zip': '5e541f7d536e694022f436df06e86b6dc7e5f81f6a1e95d098c929f5de987023',
}
check(all(sha(ROOT / name) == digest for name, digest in released.items()), 'four released ZIP packages unchanged')
archive = ROOT / 'dist/sunshine-jrc-managed-preview/sunshine-jrc-managed-3ced5058-guarded.zip'
check(archive.is_file() and sha(archive) == '7b4ccf0abab067bb3c15098e0e9a7e7d5c2aa7b497140d40d836d1d0c3916163', 'archival copy of the guarded build hash stable')
check(not (ROOT / 'dist/fusion-managed-preview').exists() and not (ROOT / 'dist/sunshine-jrc-managed-preview/sunshine-jrc-managed-3ced5058.zip').exists(), 'superseded unguarded launcher package and archive are gone')
r2 = ROOT / 'dist/fusion-managed-preview-r2/JavaRemote.zip'
check(sha(r2) == '4df29988b5caa04c4d50e0dac69d8e03d4362a08cda66971216603a5c498a72f', 'r2 launcher ZIP unchanged')

# 6. documentation exists
for doc in ['integration/FUSION-P2-BUILD-RESULT.md', 'integration/sunshine-managed/build-env/README.md', 'TESTING.md', 'MIGRATION-ROADMAP.md']:
    check((ROOT / doc).is_file() and (ROOT / doc).stat().st_size > 500, f'document present: {doc}')

print(f'ALL {ok} EVIDENCE CHECKS PASSED')
