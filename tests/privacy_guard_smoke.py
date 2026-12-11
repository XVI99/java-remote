"""Test bundled javaw pipes without sending START or touching a Windows display."""
import argparse
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('image', type=Path)
    image = parser.parse_args().image.resolve(strict=True)
    jar = image / 'app' / 'java-remote-desktop.jar'
    launcher = image / 'runtime' / 'bin' / 'javaw.exe'
    command = [str(launcher), '-Dsun.java2d.uiScale=1.0', '-cp', str(jar),
               'localremote.PrivacyGuard', '1280', '720']
    # Binary streams avoid a UTF-8 BOM being added to the ASCII control pipe.
    for data, expected in ((b'', (0, b'END OFF\n')), (b'PING\n', (0, b'END OFF\n')),
                           (b'BAD\n', (1, b'END FAILED\n'))):
        result = subprocess.run(command, input=data, capture_output=True, timeout=8)
        if (result.returncode, result.stdout) != expected:
            raise AssertionError(f'Dormant guard protocol: code {result.returncode}, output {result.stdout!r}')
    print('PASS packaged javaw pipe EOF, dormant heartbeat, and invalid command; no START sent')


if __name__ == '__main__':
    main()
