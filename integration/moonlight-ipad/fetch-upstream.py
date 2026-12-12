"""Fetch the same reviewed iOS source and submodules used by the local build."""
import subprocess
from prepare import PIN, DEPENDENCIES, ROOT, git


def fetch(path, repo, revision):
    path.mkdir(exist_ok=True, parents=True)
    if (path / '.git').exists():
        if git(path, 'rev-parse', 'HEAD').strip() != revision:
            raise ValueError(f'Unexpected source in {path.name}')
        return
    if any(path.iterdir()):
        raise ValueError(f'Expected an empty directory at {path}')
    for command in (['init', '-q'], ['fetch', '--depth=1', '--no-tags', f'https://github.com/{repo}.git', revision],
                    ['checkout', '--quiet', '--detach', revision]):
        subprocess.run(['git', '-C', str(path), *command], check=True)


if __name__ == '__main__':
    source = ROOT / 'tools' / 'moonlight-ipad-build-src'
    fetch(source, 'moonlight-stream/moonlight-ios', PIN)
    repos = {'X1Kit': 'cgutman/X1Kit', 'moonlight-common-c': 'moonlight-stream/moonlight-common-c',
             'enet': 'cgutman/enet', 'nanors': 'sleepybishop/nanors'}
    for directory, revision in DEPENDENCIES.items():
        checkout = source / directory
        fetch(checkout, repos[checkout.name], revision)
