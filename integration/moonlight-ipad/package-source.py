"""Export only the locked native preview files and its build tools."""

from argparse import ArgumentParser
import hashlib
import json
from pathlib import Path, PurePosixPath
import io
import runpy
import subprocess
import tarfile
import zipfile

from prepare import DEPENDENCIES, HERE, PIN, ROOT, prepare


GENERATED = {
    '.github/workflows/build-ipad-preview.yml': HERE / 'build-ipad-preview.yml',
    'README-JavaRemote-iPad.md': HERE / 'README.md',
}


def add_checkout(archive, checkout, prefix, pin, overlays):
    # Untracked, staged and even modified tracked upstream files stay local.
    # prepare() separately generates all first-party overlays from the same pins.
    data = subprocess.check_output(['git', '-C', str(checkout), 'archive', '--format=tar', pin])
    with tarfile.open(fileobj=io.BytesIO(data), mode='r:') as source:
        for item in source:
            if item.isdir() or (not prefix and item.name.startswith(('.github/', 'Screenshots/'))):
                continue
            path = PurePosixPath(item.name)
            if not item.isfile() or path.is_absolute() or '..' in path.parts or '.git' in path.parts:
                raise ValueError('Unexpected entry in locked source')
            name = f'{prefix}/{item.name}' if prefix else item.name
            if name in overlays:
                continue
            info = zipfile.ZipInfo(name)
            info.create_system = 3
            info.external_attr = (0o100755 if item.mode & 0o111 else 0o100644) << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, source.extractfile(item).read())


def add_generated(archive, path, name):
    if path.is_symlink() or path.resolve() != path or not path.is_file():
        raise ValueError('Missing or redirected overlay')
    info = zipfile.ZipInfo(name)
    info.create_system = 3
    info.external_attr = (0o100755 if name.endswith('.sh') else 0o100644) << 16
    info.compress_type = zipfile.ZIP_DEFLATED
    archive.writestr(info, path.read_bytes())


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--source', type=Path, default=ROOT / 'tools' / 'moonlight-ipad-build-src')
    args = parser.parse_args()
    source = args.source.resolve()
    generated = prepare(source)
    target = args.output.resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    review = runpy.run_path(str(ROOT / 'packaging/check_public.py'))['Review']()
    payload = io.BytesIO()
    with zipfile.ZipFile(payload, mode='w', compression=zipfile.ZIP_DEFLATED, compresslevel=5) as archive:
        overlays = generated | set(GENERATED)
        add_checkout(archive, source, '', PIN, overlays)
        for path, pin in DEPENDENCIES.items():
            add_checkout(archive, source / path, path, pin, overlays)
        for name in sorted(generated):
            add_generated(archive, source / name, name)
        for name, local in GENERATED.items():
            add_generated(archive, local, name)
        archive.writestr('javaremote-ipad-sources.json', json.dumps({
            'moonlightIos': PIN, 'submodules': DEPENDENCIES,
        }, indent=2) + '\n')
    review.archive(payload, source=True)
    if review.problems:
        raise ValueError('Source archive blocked by privacy review ' + repr(review.problems[:5]))
    with target.open('xb') as handle:
        handle.write(payload.getbuffer())

    with target.open('rb') as handle:
        print(f'{hashlib.file_digest(handle, "sha256").hexdigest()}  {target}')


if __name__ == '__main__':
    main()
