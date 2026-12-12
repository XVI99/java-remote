"""Reject simulator, wrong-target and incomplete iPad packages before delivery."""
from pathlib import Path
import hashlib
import plistlib
import struct
import sys
import zipfile


def check(condition, message):
    if not condition:
        raise ValueError(message)


def verify(path):
    app = 'Payload/giantsRemote.app/'
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        check(len(set(names)) == len(names) and archive.testzip() is None, 'corrupt archive')
        meta = plistlib.loads(archive.read(app + 'Info.plist'))
        check(meta['CFBundleIdentifier'] == 'io.javaremote.ipad.preview', 'wrong bundle')
        check(meta['CFBundleDisplayName'] == 'giantsRemote' and meta['CFBundleName'] == 'giantsRemote', 'wrong app name')
        check(meta['CFBundleExecutable'] == 'giantsRemote' and meta['UIDeviceFamily'] == [2], 'not iPad only')
        check(meta['CFBundleSupportedPlatforms'] == ['iPhoneOS'], 'not device SDK')
        check(not meta.get('UIRequiresFullScreen') and len(set(meta['UISupportedInterfaceOrientations~ipad'])) == 4,
              'iPad layout does not support rotation')
        check(app + 'Assets.car' in names and app + 'Lucide-LICENSE.txt' in names, 'missing resources')
        binary = archive.read(app + 'giantsRemote')
        magic, cpu, _, kind, count = struct.unpack_from('<5I', binary)
        check(magic == 0xfeedfacf and cpu == 0x100000c and kind == 2, 'expected arm64 executable')
        offset = 32
        platforms = []
        for _ in range(count):
            cmd, size = struct.unpack_from('<II', binary, offset)
            check(size >= 8 and offset + size <= len(binary), 'invalid load command')
            if cmd == 0x32:
                platforms.append(struct.unpack_from('<I', binary, offset + 8)[0])
            offset += size
        check(platforms == [2], 'Mach-O is not built for iOS devices')
        for marker in (b'JRWorkbenchView', b'JRDesktopClient', b'JRAutoBitrate', b'jrcChooseDisplay:',
                       b'jrcStartStreamControls', b'jrcCopyRemoteText', b'jrcToggleTextSync', b'jrcTogglePrivacy', b'submitSignIn',
                       b'jrcSendSessionMode', b'jrcAwaitCopy:previous:scope:local:deadline:', b'readTextSince:scope:completion:'):
            check(marker in binary, f'missing native implementation {marker!r}')
        print(f"Verified iPadOS {meta['MinimumOSVersion']}+, arm64, {meta['CFBundleIdentifier']}")
    return hashlib.sha256(path.read_bytes()).hexdigest()


if __name__ == '__main__':
    ipa = Path(sys.argv[1])
    digest = verify(ipa)
    record = f'{digest}  {ipa.name}\n'
    ipa.with_suffix('.ipa.sha256').write_text(record, encoding='ascii')
    print(record, end='')
