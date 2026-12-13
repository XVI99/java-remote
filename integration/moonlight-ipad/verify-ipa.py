"""Reject simulator, wrong-target and incomplete iPad packages before delivery."""
from pathlib import Path
import hashlib
import plistlib
import re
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
        check(len({n.casefold() for n in names}) == len(names) and archive.testzip() is None, 'corrupt archive')
        for name in names:
            member = Path(name)
            check((name == "Payload/" or name.startswith(app)) and ".." not in member.parts
                  and "\\" not in name and member.suffix.lower() not in {
                      ".pfx",".p12",".pem",".key",".crt",".mobileprovision",".log",".ini",".sqlite",".db",".dmp"
                  } and member.name.lower() not in {"credentials.json", "sunshine-state.json", "devices.json", ".env"},
                  "non-application file in package")
            data = archive.read(name)
            check(not re.search(rb"-----BEGIN (?:EC |RSA |OPENSSH )?PRIVATE KEY-----\s+[A-Za-z0-9+/]{32}",data)
                  and not re.search(rb"(?i)[a-z]:[\\/]+Users[\\/]+[^\\/\s]+[\\/]",data)
                  and not re.search(rb"(?:github_pat_|tskey-[a-z]+-|gh[pousr]_)[A-Za-z0-9_-]{24,}", data),
                  "package contains private state")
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
        for marker in (b'JRWorkbenchView', b'JRDesktopClient', b'JRAutoBitrate', b'jrcChooseDisplay:', b'jrcReplaceDisplay:', b'jrScreenKey',
                       b'jrcStartStreamControls', b'jrcCopyRemoteText', b'jrcToggleTextSync', b'jrcTogglePrivacy', b'submitSignIn',
                       b'jrcChooseLiveFormat:', b'jrcApplyWidth:height:fps:', b'requestFormat:host:autoKbps:completion:',
                       b'JRFileUpload', b'JRFileSheet', b'jrcSendFileTo:', b'confirmSend', b'confirmPairing',
                       b'JRFileReceiver', b'JRFileDownload', b'JRFileInboxSheet', b'JRFileFolder', b'jrcOpenInbox',
                       b'JRFileBrowser', b'JRFileGrant', b'jrcBrowseFilesOn:', b'toggleShare', b'browseRemote',
                       b'fileChallenge', b'controlPem', b'controlProof',
                       b'jrcTryRecovery:', b'jrcPreparePaste', b'JRClipTransfer', b'jrcExchangeClipboard:automatic:', b'advanceClipboard:valid:pace:completion:',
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
