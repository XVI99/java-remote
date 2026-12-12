"""Exercise a disposable loopback-only, watch-only 2K stream. No desktop images or clipboard are saved."""
from pathlib import Path
import argparse, os, subprocess, tempfile, time, re, shutil

root = Path(__file__).resolve().parents[3]
parser = argparse.ArgumentParser()
parser.add_argument('executable', type=Path)
parser.add_argument('--ms', type=int, default=45000)
parser.add_argument('--stage', type=Path, default=root/'tools/sunshine-jrc-stage-viewport')
layout = parser.add_mutually_exclusive_group()
layout.add_argument('--dual', action='store_true', help='Capture two physical displays with temporary colour markers')
layout.add_argument('--wide', action='store_true', help='Use a 5120x1440 encoder target for a single real source')
args = parser.parse_args()
client = args.executable.resolve()
assert 30000 <= args.ms <= 600000 and client.is_file()
assert '"verification":true' in re.sub(r'\s+', '', (client.parent/'jrc-client-build.json').read_text(encoding="utf-8-sig"))
work = Path(tempfile.mkdtemp(prefix='JavaRemote-workbench-qa-stream-'))
print('Isolated media fixture', work, flush=True)
(work/'portable.dat').touch()
(work/'local').mkdir()
env = dict(os.environ, JRC_WORKBENCH_VERIFY_DIR=str(work), JRC_WORKBENCH_VERIFY_LOOPBACK='1',
           JRC_WORKBENCH_VERIFY_QUALITY='1440p60', JRC_WORKBENCH_SOAK_MS=str(args.ms),
           JRC_WORKBENCH_VERIFY_MBPS='32', LOCALAPPDATA=str(work/'local'),
           APPDATA=str(work/'local'), QT_MEDIA_BACKEND='windows')
if args.wide: env['JRC_WORKBENCH_VERIFY_WIDE']='1'
fixture = ['java', '-Dsun.java2d.uiScale=1.0', '-Dfile.encoding=UTF-8', '-cp', os.pathsep.join(str(root/d) for d in ('build/classes','build/test-classes')),
           'localremote.LocalStreamFixture', str(args.stage.resolve()/'jrc-managed-build.json'), str(work)]
if args.dual:
    env['JRC_WORKBENCH_VERIFY_DUAL']='1'
    fixture.append('--dual')
hostlog = work/'host.log'
clientlog = work/'client.log'
intent = work/'pair.test'
def report():
    if not hostlog.exists(): return ''
    return hostlog.read_text(encoding='utf-8', errors='replace')
with hostlog.open('wb') as log, clientlog.open('wb') as out:
    host = subprocess.Popen(fixture, cwd=work, env=env, stdin=subprocess.PIPE, stdout=log, stderr=log)
    player = None
    try:
        start = time.monotonic()
        while 'READY private' not in report():
            if host.poll() is not None or time.monotonic()-start > 90:
                raise RuntimeError('Host startup failed: '+report()[-700:])
            time.sleep(.25)
        player = subprocess.Popen([str(client)],cwd=work,env=env,stdout=out,stderr=out)
        print('Watch-only client started', flush=True)
        start = time.monotonic()
        approved = False
        while player.poll() is None:
            if time.monotonic()-start > args.ms/1000+105: raise TimeoutError('Loopback session timed out')
            if not approved and intent.is_file():
                data = intent.read_bytes()
                assert re.fullmatch(b'[0-9a-f]{64}[0-9]{4}', data)
                host.stdin.write(b'intent '+data+b'\n')
                host.stdin.flush()
                time.sleep(1)
                if 'PAIRED confirmed' in report():
                    print('Native pairing and certificate readback passed',flush=True)
                    approved = True
                    intent.unlink()
            time.sleep(.25)
        print('Client exit',player.returncode,flush=True)
        print('\n'.join(line[:190] for line in clientlog.read_text(encoding='utf8',errors='replace').splitlines()
                       if 'Loopback ' in line or 'Fixture ' in line or 'Error:' in line)[-1900:],flush=True)
        if not approved or player.returncode: raise RuntimeError('Watch-only verification failed')
    finally:
        intent.unlink(missing_ok=True)
        if player and player.poll() is None:
            player.terminate()
            player.wait(10)
        if host.poll() is None:
            host.stdin.close()
            host.wait(40)
        # Keep only diagnostic logs. All credential files belong to this unique disposable directory.
        if work.resolve().parent==Path(tempfile.gettempdir()).resolve() and work.name.startswith('JavaRemote-workbench-qa-stream-'):
            for p in work.iterdir():
                if p in (hostlog,clientlog): continue
                if p.is_dir() and not p.is_symlink(): shutil.rmtree(p)
                else: p.unlink()
