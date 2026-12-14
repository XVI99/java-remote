"""Exercise a disposable loopback-only, watch-only 2K stream. No desktop images or clipboard are saved."""
from pathlib import Path
import argparse, os, subprocess, tempfile, time, re, shutil

root = Path(__file__).resolve().parents[3]
parser = argparse.ArgumentParser()
parser.add_argument('executable', type=Path)
parser.add_argument('--ms', type=int, default=45000)
parser.add_argument('--stage', type=Path, default=root/'tools/sunshine-jrc-stage-live-desktop')
parser.add_argument('--start-format', choices=('720p30','720p60','1080p30','1080p60','1440p30','1440p60'),
                    default='1440p60', help='Initial negotiated mode for live changes')
mode = parser.add_mutually_exclusive_group()
mode.add_argument('--live-format', action='store_true', help='Exercise 720p/1080p/1440p and FPS changes on one session')
mode.add_argument('--packet-loss', action='store_true', help='Drop ten bursts of incoming loopback video, using real transport feedback')
mode.add_argument('--clean', action='store_true', help='Real loopback with neither synthetic feedback nor injected loss')
layout = parser.add_mutually_exclusive_group()
layout.add_argument('--dual', action='store_true', help='Capture two physical displays with temporary colour markers')
layout.add_argument('--wide', action='store_true', help='Use a 5120x1440 encoder target for a single real source')
args = parser.parse_args()
client = args.executable.resolve()
assert 30000 <= args.ms <= 600000 and client.is_file()
assert args.live_format or args.start_format=='1440p60'
assert '"verification":true' in re.sub(r'\s+', '', (client.parent/'jrc-client-build.json').read_text(encoding="utf-8-sig"))
work = Path(tempfile.mkdtemp(prefix='JavaRemote-workbench-qa-stream-'))
print('Isolated media fixture', work, flush=True)
(work/'portable.dat').touch()
(work/'local').mkdir()
env = dict(os.environ, JRC_WORKBENCH_VERIFY_DIR=str(work), JRC_WORKBENCH_VERIFY_LOOPBACK='1',
           JRC_WORKBENCH_VERIFY_QUALITY=args.start_format, JRC_WORKBENCH_SOAK_MS=str(args.ms),
           JRC_WORKBENCH_VERIFY_MBPS='32', LOCALAPPDATA=str(work/'local'),
           APPDATA=str(work/'local'), QT_MEDIA_BACKEND='windows')
for mode in ('CLEAN','PACKET_LOSS','LIVE_FORMAT','WIDE','DUAL'):
    env.pop('JRC_WORKBENCH_VERIFY_'+mode,None)
if args.clean or args.packet_loss:
    assert not args.wide and not args.dual
    if args.packet_loss: assert args.ms >= 90000, 'Allow time to recover after the final burst'
    env['JRC_WORKBENCH_VERIFY_'+('CLEAN' if args.clean else 'PACKET_LOSS')]='1'
if args.wide: env['JRC_WORKBENCH_VERIFY_WIDE']='1'
if args.live_format:
    assert not args.wide and not args.dual and args.ms >= 45000
    env['JRC_WORKBENCH_VERIFY_LIVE_FORMAT']='1'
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
def safe_client_lines():
    for line in clientlog.read_text(encoding='utf8',errors='replace').splitlines():
        if re.search(r'Qt (?:Info|Critical): (?:Loopback |Fixture )',line) and '://' not in line:
            yield line[:190]
with hostlog.open('wb') as log, clientlog.open('wb') as out:
    host = subprocess.Popen(fixture, cwd=work, env=env, stdin=subprocess.PIPE, stdout=log, stderr=log)
    player = None
    try:
        start = time.monotonic()
        while 'READY private' not in report():
            if host.poll() is not None or time.monotonic()-start > 90:
                raise RuntimeError('Host startup failed: '+report()[-700:])
            time.sleep(.25)
        if args.live_format:
            # Keep the viewer off the source desktop to avoid visual feedback.
            from isolated_player import PrivatePlayer
            player = PrivatePlayer(client,work,env,out)
        else:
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
        print('\n'.join(safe_client_lines())[-4200:],flush=True)
        if not approved or player.returncode: raise RuntimeError('Watch-only verification failed')
    finally:
        intent.unlink(missing_ok=True)
        if player and player.poll() is None:
            player.terminate()
            player.wait(10)
        if host.poll() is None:
            host.stdin.close()
            host.wait(40)
        # Filter out upstream diagnostic URLs, temporary pairing material and host identities.
        safe_client = list(safe_client_lines())
        safe_host = [line.split(' at ')[0] for line in report().splitlines()
                     if line.startswith(('READY private','PAIRED confirmed','REJECTED identity'))]
        # Keep only diagnostic logs. All credential files belong to this unique disposable directory.
        if work.resolve().parent==Path(tempfile.gettempdir()).resolve() and work.name.startswith('JavaRemote-workbench-qa-stream-'):
            for p in work.iterdir():
                if p in (hostlog,clientlog): continue
                if p.is_dir() and not p.is_symlink(): shutil.rmtree(p)
                else: p.unlink()
            if player and player.poll() is not None and host.poll() is not None:
                for stream, lines in [(out,safe_client),(log,safe_host)]:
                    stream.seek(0)
                    stream.truncate()
                    stream.write(("\n".join(lines)+"\n").encode("utf-8"))
