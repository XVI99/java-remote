"""Phase B6: verify the staged runtime with objdump (no toolchain DLL may leak) and write jrc-managed-build.json.

The manifest records the pinned source/patch identity and the SHA-256 of every runtime file.
The Java launcher separately pins reviewed inventories. This script never executes sunshine.exe.
"""
import argparse, datetime, hashlib, json, re, subprocess, sys
import os
from pathlib import Path

DEV = Path(os.environ.get("JRC_TOOLS_DIR") or Path(os.environ.get("LOCALAPPDATA", Path.home())) / "giantsRemote-build")

ROOT = Path(__file__).resolve().parents[3]          # java-remote
STAGE = ROOT / 'tools' / 'sunshine-jrc-stage-managed-privacy'
OBJDUMP = (DEV / 'msys64/ucrt64/bin/objdump.exe')
TOOLCHAIN_BIN = (DEV / 'msys64/ucrt64/bin')
SOURCE_COMMIT = '3ced505895a5ed9304e46915d419c51670dc403a'
PATCH_ID = 'jrc-managed-v1'
PATCH_SHA = 'c555bfb4e2bc5379dcfbcde45890777dba7127e70556135ce7fe1abba8e048b9'
GUARD_ID = 'jrc-fail-closed-v1'
GUARD_SHA = '45cc41f58e7e331cb88e683a7813669f7b44e706ee5ac3464c5d6db090916da6'
EFFECTIVE_MODE_ID = 'jrc-effective-managed-mode-v1'
EFFECTIVE_MODE_SHA = 'd9cb8fffabcf812b9204370ffe3955b236ab52f2933f66bb9e27d6562d8462a2'
DISPLAY_TARGET_ID = 'jrc-stable-display-target-v1'
DISPLAY_TARGET_SHA = 'e1d7014cc1b2691cab5b81fab4dac8e214aae8642647d945e7cd3d35180432aa'
DISPLAY_CANVAS_ID = 'jrc-direct-desktop-canvas-v1'
DISPLAY_CANVAS_SHA = '9d7e7b386fc074471985ba966b3aabfaa3f5d7faca2836386f92079d2094dd7e'
CAPTURE_LEASE_ID = 'jrc-physical-capture-lease-v1'
CAPTURE_LEASE_SHA = '5e9e427a5cd06d98459bdbedcd68d9c51b86e13e3b24c6211210cb1a033416fc'
MANAGED_PRIVACY_ID = 'jrc-managed-privacy-requests-v1'
MANAGED_PRIVACY_SHA = '7e58579555b842863b80485bae2cbb38e32e24af3cead8ebd0d5fbbb50322412'
VIRTUAL_DISPLAY_ID = 'jrc-owned-virtual-display-v1'
VIRTUAL_DISPLAY_SHA = 'dc34ab037f81da5b510a2147c1ec12b3cfeff24e04ec6845b5be7a40296bda93'
VIRTUAL_PRIVACY_ID = 'jrc-vdd-physical-privacy-v1'
VIRTUAL_PRIVACY_SHA = 'b19ba2fa7e1a314c2cf811bc2e880e32cb10530573a1b45f69b3844f4099569b'
CANVAS_RETIRE_ID = 'jrc-canvas-input-retirement-v1'
CANVAS_RETIRE_SHA = '2603e9b5494010597aa8c925227e87c90884fb0367b16d7d657f923ab9f092c9'
CANVAS_HEARTBEAT_ID = 'jrc-canvas-control-heartbeat-v1'
CANVAS_HEARTBEAT_SHA = 'a440124be8469f4e836ea11c8f1528349f3a436ef38dabaadf9d78eeb8d1f938'
CANVAS_PICK_ID = 'jrc-canvas-point-selection-v1'
CANVAS_PICK_SHA = '4c7a2009098b9d5d4cea54455ed450e5b7e6f3e6b5d309a0b88b7ba4684618e6'
FIXED_CADENCE_ID = 'jrc-paced-fixed-physical-display-v1'
FIXED_CADENCE_SHA = '1d9e58974d7b49f49d0c92141f5e819a9e71a4358ea12331319bc68efd7aec11'
DISPLAY_RECONNECT_ID = 'jrc-display-switch-reconnect-v1'
DISPLAY_RECONNECT_SHA = '6ca7150f81d738052a9ba08b021e8a37af3de68a4220d746299b34876a0d6919'
DESKTOP_SERVICES_ID = 'jrc-paired-desktop-services-v1'
DESKTOP_SERVICES_SHA = '9c9c591b33c91e20a99315ac96e54272184e321be9adbb465dd07869513ffbc4'
MAX_FILES, MAX_TOTAL = 4096, 1024 * 1024 * 1024


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def imports(pe: Path) -> list[str]:
    out = subprocess.run([str(OBJDUMP), '-p', str(pe)], capture_output=True, text=True, check=True).stdout
    return sorted(set(re.findall(r'^\s*DLL Name:\s*(\S+)', out, re.M)))


def machine(pe: Path) -> int:
    data = pe.read_bytes()[:4096]
    off = int.from_bytes(data[0x3c:0x40], 'little')
    assert data[:2] == b'MZ' and data[off:off + 4] == b'PE\0\0', 'not a PE image'
    return int.from_bytes(data[off + 4:off + 6], 'little')


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    profiles = parser.add_mutually_exclusive_group()
    profiles.add_argument('--owned-virtual-display', action='store_true')
    profiles.add_argument('--virtual-display-privacy', action='store_true')
    profiles.add_argument('--canvas-input-retirement', action='store_true')
    profiles.add_argument('--canvas-control-heartbeat', action='store_true')
    profiles.add_argument('--canvas-point-selection', action='store_true')
    profiles.add_argument('--paced-fixed-display', action='store_true')
    profiles.add_argument('--display-reconnect', action='store_true')
    profiles.add_argument('--desktop-services', action='store_true')
    profiles.add_argument('--account-peers', action='store_true')
    profiles.add_argument('--window-services', action='store_true')
    profiles.add_argument('--live-rate', action='store_true')
    profiles.add_argument('--session-access', action='store_true')
    profiles.add_argument('--viewport', action='store_true')
    profiles.add_argument('--live-desktop', action='store_true')
    args = parser.parse_args()
    if args.live_desktop:
        args.viewport = True
    if args.viewport:
        args.session_access = True
    if args.session_access:
        args.live_rate = True
    if args.live_rate:
        args.window_services = True
    if args.account_peers or args.window_services:
        args.desktop_services=True
    stage = STAGE.with_name('sunshine-jrc-stage-owned-vdd') if args.owned_virtual_display else STAGE
    if args.virtual_display_privacy:
        stage = STAGE.with_name('sunshine-jrc-stage-vdd-privacy')
    if args.canvas_input_retirement:
        stage = STAGE.with_name('sunshine-jrc-stage-canvas-retirement')
    if args.canvas_control_heartbeat:
        stage = STAGE.with_name('sunshine-jrc-stage-canvas-heartbeat')
    if args.canvas_point_selection:
        stage = STAGE.with_name('sunshine-jrc-stage-canvas-point-selection-r2')
    if args.paced_fixed_display:
        stage = STAGE.with_name('sunshine-jrc-stage-fixed-cadence')
    if args.display_reconnect:
        stage = STAGE.with_name('sunshine-jrc-stage-display-reconnect')
    if args.desktop_services:
        stage = STAGE.with_name('sunshine-jrc-stage-desktop-services')
    if args.account_peers:
        stage = STAGE.with_name('sunshine-jrc-stage-account-peers')
    if args.window_services:
        stage = STAGE.with_name('sunshine-jrc-stage-window-services')
    if args.live_rate:
        stage = STAGE.with_name('sunshine-jrc-stage-live-rate')
    if args.session_access:
        stage = STAGE.with_name('sunshine-jrc-stage-session-access')
    if args.viewport:
        stage = STAGE.with_name('sunshine-jrc-stage-viewport')
    if args.live_desktop:
        stage = STAGE.with_name('sunshine-jrc-stage-live-desktop')
    paced_display = args.paced_fixed_display or args.display_reconnect or args.desktop_services
    canvas_pick = args.canvas_point_selection or paced_display
    canvas_heartbeat = args.canvas_control_heartbeat or canvas_pick
    canvas_retirement = args.canvas_input_retirement or canvas_heartbeat
    virtual_privacy = args.virtual_display_privacy or canvas_retirement
    virtual_display = args.owned_virtual_display or virtual_privacy
    exe = stage / 'sunshine.exe'
    assert exe.is_file() and machine(exe) == 0x8664, 'sunshine.exe must be an AMD64 PE'
    image = exe.read_bytes()
    # The launch gate must be compiled in: its refusal text, the capability flag and the dialog caption (UTF-16LE).
    assert b'refusing to start (' in image and b'"refusesUnmanagedLaunch":true' in image, 'fail-closed launch gate missing from sunshine.exe'
    assert b'effective jrc_managed_mode must be enabled' in image, 'parsed-mode validation missing from sunshine.exe'
    assert b'"stableDisplayTarget":true' in image, 'display binding missing from sunshine.exe'
    assert b'"directDisplayCanvas":true' in image, 'direct desktop canvas missing from sunshine.exe'
    assert b'"physicalCaptureLease":true' in image and b'/api/jrc/physical-capture' in image, 'capture lease route missing'
    assert b'"managedPrivacyRequests":true' in image and b'/api/jrc/privacy-authorization' in image, 'privacy authorization route missing'
    assert '受控'.encode('utf-16-le') in image, 'launch-gate dialog text missing from sunshine.exe'
    if virtual_display:
        assert b'JavaRemote virtual display target is unavailable' in image, 'virtual display binding missing'
    if virtual_privacy:
        assert b'"virtualDisplayPrivacy":true' in image, 'virtual display privacy capability missing'
    if canvas_retirement:
        assert b'JavaRemote released held input from a retired desktop canvas' in image, 'canvas input retirement missing'
    if canvas_heartbeat:
        assert b'JavaRemote canvas control heartbeat expired' in image, 'canvas control heartbeat missing'
    if canvas_pick:
        assert b'"canvasPointSelection":true' in image and b'canvasPick' in image, 'canvas point selection missing'
    if paced_display:
        assert b'JavaRemote paced fixed display interval:' in image and b'JavaRemote fixed display cadence:' in image, 'fixed display pacing missing'
    if args.display_reconnect:
        assert b'"displaySwitchReconnect":true' in image and b'/api/jrc/shutdown-for-display-switch' in image, 'display reconnect missing'
    manifest_path = stage / 'jrc-managed-build.json'
    assert not manifest_path.exists(), 'refusing to overwrite an existing manifest'

    files, total = [], 0
    for path in sorted(p for p in stage.rglob('*') if p.is_file()):
        rel = path.relative_to(stage).as_posix()
        assert not path.is_symlink() and '..' not in path.parts, rel
        assert not rel.lower().startswith('config/'), f'config must not ship: {rel}'
        assert not rel.lower().startswith(('tools/', 'scripts/')), f'installer/service material must not ship: {rel}'
        assert path.suffix.lower() not in ('.ps1', '.bat', '.cmd', '.msi', '.exe~'), f'script/installer must not ship: {rel}'
        assert path.suffix.lower() == '.exe' or rel == 'zlib1.dll' or rel.startswith('assets/'), f'unexpected staged file: {rel}'
        assert path.name not in ('jrc-instance.json', 'jrc-managed-build.json'), rel
        size = path.stat().st_size
        total += size
        assert total <= MAX_TOTAL, 'staged runtime exceeds 1 GiB'
        files.append({'path': rel, 'sha256': sha256(path), 'bytes': size})
    assert len(files) <= MAX_FILES
    names = {f['path'] for f in files}
    assert 'zlib1.dll' in names, 'upstream hardening requires zlib1.dll beside sunshine.exe'
    assert any(p.startswith('assets/web/') for p in names), 'web UI assets missing'
    assert any(p.startswith('assets/shaders/') for p in names), 'shaders missing'

    # Upstream CI linkage rule: only Windows-system/API-set DLLs and zlib1.dll; nothing from the toolchain bin dir.
    problems = []
    for pe in (exe, stage / 'zlib1.dll'):
        for dll in imports(pe):
            if dll.lower() == 'zlib1.dll' or dll.lower().startswith(('api-ms-win-', 'ext-ms-win-')):
                continue
            if (TOOLCHAIN_BIN / dll).exists():
                problems.append(f'{pe.name}: toolchain DLL leaked -> {dll}')
    if problems:
        print('\n'.join(problems)); return 3
    exe_imports = imports(exe)

    key = {}
    for line in (Path(__file__).parent / 'msys2-key-packages.txt').read_text().splitlines():
        name, _, version = line.partition(' ')
        key[name] = version
    manifest = {
        'schema': 1,
        'integrationProtocol': 1,
        'sourceCommit': SOURCE_COMMIT,
        'managedPatchId': PATCH_ID,
        'managedPatchSha256': PATCH_SHA,
        # Every patch that changes runtime behaviour is pinned here, in application order; the Java launcher
        # refuses builds whose list differs. Build-system-only patches (0002) are recorded separately below.
        'runtimePatches': [
            {'id': PATCH_ID, 'sha256': PATCH_SHA},
            {'id': GUARD_ID, 'sha256': GUARD_SHA},
            {'id': EFFECTIVE_MODE_ID, 'sha256': EFFECTIVE_MODE_SHA},
            {'id': DISPLAY_TARGET_ID, 'sha256': DISPLAY_TARGET_SHA},
            {'id': DISPLAY_CANVAS_ID, 'sha256': DISPLAY_CANVAS_SHA},
            {'id': CAPTURE_LEASE_ID, 'sha256': CAPTURE_LEASE_SHA},
            {'id': MANAGED_PRIVACY_ID, 'sha256': MANAGED_PRIVACY_SHA},
        ],
        'failClosedPatchId': GUARD_ID,
        'failClosedPatchSha256': GUARD_SHA,
        'buildPatches': [{'id': 'build-skip-wix-without-dotnet-sdk', 'scope': 'cmake/packaging/windows_wix.cmake only; no runtime effect',
                          'sha256': '0722f2bb863ce911d9e05bbf2cd56e931429b4494aee37f1078b32cebbef8f05'}],
        'builtAt': datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds'),
        'toolchain': {'msys2Base': '2026-11-20', 'environment': 'UCRT64', 'packages': key,
                      'node': 'v24.24.0 (official win-x64 zip, SHA-256 verified)', 'buildType': 'Release'},
        'sunshineExeSha256': sha256(exe),
        'sunshineImports': exe_imports,
        'fileCount': len(files), 'totalBytes': total,
        'files': files,
        'notRun': 'sunshine.exe was never executed by the build; capabilities/startup are verified only by the Java launcher after local approval',
    }
    if virtual_display:
        manifest['runtimePatches'].append({'id': VIRTUAL_DISPLAY_ID, 'sha256': VIRTUAL_DISPLAY_SHA})
    if virtual_privacy:
        manifest['runtimePatches'].append({'id': VIRTUAL_PRIVACY_ID, 'sha256': VIRTUAL_PRIVACY_SHA})
    if canvas_retirement:
        manifest['runtimePatches'].append({'id': CANVAS_RETIRE_ID, 'sha256': CANVAS_RETIRE_SHA})
    if canvas_heartbeat:
        manifest['runtimePatches'].append({'id': CANVAS_HEARTBEAT_ID, 'sha256': CANVAS_HEARTBEAT_SHA})
    if canvas_pick:
        manifest['runtimePatches'].append({'id': CANVAS_PICK_ID, 'sha256': CANVAS_PICK_SHA})
    if paced_display:
        manifest['runtimePatches'].append({'id': FIXED_CADENCE_ID, 'sha256': FIXED_CADENCE_SHA})
    if args.display_reconnect or args.desktop_services:
        manifest['runtimePatches'].append({'id': DISPLAY_RECONNECT_ID, 'sha256': DISPLAY_RECONNECT_SHA})
    if args.desktop_services:
        assert b'/jrc/desktop' in image and b'/jrc/clipboard' in image, 'paired desktop routes missing'
        manifest['runtimePatches'].append({'id': DESKTOP_SERVICES_ID, 'sha256': DESKTOP_SERVICES_SHA})
    if args.live_rate:
        patch = Path(__file__).resolve().parents[1] / 'patches/0017-live-rate.patch'
        assert b'encoderKbps' in image and sha256(patch) == "0832993ffa5858f7311e3cde6d8c485fac96dbeeaba718651f91821a6c231988"
        manifest['runtimePatches'].append({'id': 'jrc-live-rate-v1', 'sha256': sha256(patch)})
    if args.session_access:
        patch = Path(__file__).resolve().parents[1] / 'patches/0018-session-access.patch'
        assert all(key in image for key in (b'sessionAccess', b'textScope', b'clipboardRevision'))
        assert sha256(patch) == "d78bb6524a6f89b0c3298f56d7567aab1a247b685596985fa89414c61ca89fc9"
        manifest['runtimePatches'].append({'id': 'jrc-session-access-v1', 'sha256': sha256(patch)})
    if args.viewport:
        patch = Path(__file__).resolve().parents[1] / 'patches/0019-single-display-stream.patch'
        assert 'assets/web/sunshine-esm-stats.json' not in names, "private bundler report must not ship"
        assert b'jrcScreen' in image and b'screenKey' in image
        assert sha256(patch) == "8f267ac201fde9f21d401032eec4367491c01b9abea031df2fd0b05eeefb44bb"
        manifest['runtimePatches'].append({'id': 'jrc-single-display-stream-v1', 'sha256': sha256(patch)})
    if args.live_desktop:
        assert all(key in image for key in (b'/jrc/format', b'liveFormat', b'/jrc/clipboard/v2', b'clipboardBundle'))
        for name, source, digest in (
            ('jrc-live-format-v1', 'patches/0020-live-format.patch', "7664e5372a3def81355f522ce1079e34562b70544e07db833dc2278eaf9e5beb"),
            ('jrc-clipboard-v2', 'patches/0021-clipboard.patch', "9bed35106060c034be2759651772fbfd35f1cb84353f4c4d8d96a1459a75810b"),
            ('jrc-clipboard-formats-v2', 'desktop-services/jrc_clipboard.hpp', "c9ed46cd6ad3d377a7eaecbf43bc5a470dcac0f30307c881a375b9374b2b6107"),
        ):
            assert sha256(Path(__file__).resolve().parents[1] / source) == digest
            manifest['runtimePatches'].append({'id': name, 'sha256': digest})
    manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
    print(json.dumps({k: manifest[k] for k in ('schema', 'sourceCommit', 'managedPatchId', 'managedPatchSha256', 'sunshineExeSha256', 'fileCount', 'totalBytes')}, indent=2))
    print('imports:', ', '.join(exe_imports))
    print('PASS staged runtime verified; manifest written:', manifest_path)
    return 0


if __name__ == '__main__':
    sys.exit(main())
