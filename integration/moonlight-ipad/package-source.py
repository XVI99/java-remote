"""Export only the locked native preview files and its build tools."""

from argparse import ArgumentParser
import hashlib
import json
from pathlib import Path, PurePosixPath
import stat
import zipfile

from prepare import DEPENDENCIES, HERE, PIN, PROJECT, ROOT, git, prepare


GENERATED = {
    'Limelight/JavaRemoteDeviceButton.inc': HERE / 'JavaRemoteDeviceButton.inc',
    'Limelight/Network/JavaRemoteDiscovery.inc': HERE / 'JavaRemoteDiscovery.inc',
    'Limelight/ViewControllers/JavaRemoteWorkbenchHosts.inc': HERE / 'JavaRemoteWorkbenchHosts.inc',
    'Limelight/ViewControllers/JavaRemoteStreamControls.inc': HERE / 'JavaRemoteStreamControls.inc',
    f'{PROJECT}/xcshareddata/xcschemes/JavaRemote iPad.xcscheme': None,
    '.github/workflows/build-ipad-preview.yml': HERE / 'build-ipad-preview.yml',
    'README-JavaRemote-iPad.md': HERE / 'README.md',
    'build-ios.sh': HERE / 'build-ios.sh',
}


def add_checkout(archive, checkout, prefix):
    for record in git(checkout, 'ls-files', '--stage', '-z').split('\0'):
        if not record:
            continue
        attributes, path = record.split('\t', 1)
        mode, _, stage = attributes.split()
        if stage != '0':
            raise ValueError(f'Unmerged path: {path}')
        if mode == '160000' or not prefix and path.startswith('.github/'):
            continue
        relative = PurePosixPath(path)
        if relative.is_absolute() or '..' in relative.parts or '.git' in relative.parts:
            raise ValueError(f'Unexpected path: {path}')
        name = f'{prefix}/{path}' if prefix else path
        if mode == '120000':
            link = zipfile.ZipInfo(name)
            link.create_system = 3
            link.external_attr = (stat.S_IFLNK | 0o777) << 16
            archive.writestr(link, git(checkout, 'show', f'HEAD:{path}'))
        else:
            archive.write(checkout / path, name)


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--source', type=Path, default=ROOT / 'tools' / 'moonlight-ipad-build-src')
    args = parser.parse_args()
    source = args.source.resolve()
    prepare(source)
    target = args.output.resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(target, mode='x', compression=zipfile.ZIP_DEFLATED, compresslevel=5) as archive:
        add_checkout(archive, source, '')
        for path in DEPENDENCIES:
            add_checkout(archive, source / path, path)
        for name, local in GENERATED.items():
            archive.write(local or (source / name), name)
        archive.writestr('javaremote-ipad-sources.json', json.dumps({
            'moonlightIos': PIN, 'submodules': DEPENDENCIES,
        }, indent=2) + '\n')

    with target.open('rb') as handle:
        print(f'{hashlib.file_digest(handle, "sha256").hexdigest()}  {target}')


if __name__ == '__main__':
    main()
