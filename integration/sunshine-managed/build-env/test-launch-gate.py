"""Real test of the fail-closed launch gate (patch 0003): every non-launcher command line must be refused.

This DOES execute sunshine.exe, which is the point: a bare launch must now be harmless. Safety nets:
JRC_SILENT=1 hides the dialog (never enables a launch); each case is killed if it does not exit within 10 s;
the stage directory, %ProgramData%\\Sunshine, the process table and the port range are compared before/after.
"""
import json, os, pathlib, subprocess, sys, tempfile, time

ROOT = pathlib.Path(__file__).resolve().parents[3]
STAGE = ROOT / 'tools' / 'sunshine-jrc-stage'
EXE = STAGE / 'sunshine.exe'
PD = pathlib.Path(os.environ['ProgramData']) / 'Sunshine'
results = []


def ps(snippet):
    """Run a read-only PowerShell snippet reliably (EncodedCommand avoids native argument-quoting pitfalls)."""
    import base64
    encoded = base64.b64encode(snippet.encode('utf-16-le')).decode('ascii')
    return subprocess.run(['powershell.exe', '-NoProfile', '-EncodedCommand', encoded], capture_output=True,
                          encoding='utf-8', errors='replace').stdout.split()


def state():
    procs = ps("@(Get-Process -Name sunshine -ErrorAction SilentlyContinue).Count; "
               "@(Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | "
               "Where-Object { $_.LocalPort -ge 47984 -and $_.LocalPort -le 48010 }).Count")
    assert len(procs) == 2, f'unexpected state query output: {procs!r}'
    pd = sorted((p.name, p.stat().st_size) for p in PD.iterdir()) if PD.exists() else []
    return {'sunshine_processes': int(procs[0]), 'listeners': int(procs[1]), 'program_data': pd,
            'stage_config_dir': (STAGE / 'config').exists()}


def run(args, cwd=STAGE):
    env = dict(os.environ, JRC_SILENT='1')
    started = time.time()
    try:
        p = subprocess.run([str(EXE), *args], cwd=str(cwd), env=env, capture_output=True, timeout=10)
        return p.returncode, p.stdout.decode('utf-8', 'replace'), p.stderr.decode('utf-8', 'replace'), time.time() - started, False
    except subprocess.TimeoutExpired:
        return None, '', '', time.time() - started, True


def case(name, args, expect_code, expect_text, cwd=STAGE):
    code, out, err, elapsed, killed = run(args, cwd)
    text = out + err
    ok = code == expect_code and expect_text in text and not killed
    results.append(ok)
    print(f"{'PASS' if ok else 'FAIL'} {name}: exit={code} in {elapsed:.2f}s" + (f" | {expect_text!r}" if ok else f" | stdout={out[:200]!r} stderr={err[:200]!r}"))


def main():
    before = state()
    print('before:', before)
    assert before['sunshine_processes'] == 0 and before['listeners'] == 0 and not before['stage_config_dir'], 'start from a quiet machine'
    tmp = pathlib.Path(tempfile.mkdtemp(prefix='jrc-gate-'))
    (tmp / 'plain.conf').write_text('port = 47989\nsunshine_name = plain\n', encoding='utf-8')
    (tmp / 'commented.conf').write_text('# jrc_managed_mode = enabled\nport = 47989\n', encoding='utf-8')
    (tmp / 'other.conf').write_text('jrc_managed_mode = disabled\n', encoding='utf-8')

    case('double-click (no arguments) is refused', [], 2, 'started without arguments, e.g. by double-click')
    case('--version is refused', ['--version'], 2, 'command-line options are not supported')
    case('--creds u p is refused (3 arguments hit the count rule first)', ['--creds', 'u', 'p'], 2, 'unsupported number of arguments')
    case('a lone --creds option is refused as an option', ['--creds'], 2, 'command-line options are not supported')
    case('two positional arguments are refused', [str(tmp / 'plain.conf'), 'extra'], 2, 'unsupported number of arguments')
    case('missing config file is refused', [str(tmp / 'nope.conf')], 2, 'config does not declare jrc_managed_mode = enabled')
    case('config without the managed key is refused', [str(tmp / 'plain.conf')], 2, 'config does not declare jrc_managed_mode = enabled')
    case('commented-out managed key is refused', [str(tmp / 'commented.conf')], 2, 'config does not declare jrc_managed_mode = enabled')
    case('explicitly disabled managed mode is refused', [str(tmp / 'other.conf')], 2, 'config does not declare jrc_managed_mode = enabled')
    code, out, err, elapsed, killed = run(['--jrc-capabilities'])
    caps = json.loads(out) if out.strip().startswith('{') else {}
    ok = code == 0 and caps.get('refusesUnmanagedLaunch') is True and caps.get('managedShutdownApi') is True and not killed
    results.append(ok)
    print(f"{'PASS' if ok else 'FAIL'} --jrc-capabilities still answers: exit={code} in {elapsed:.2f}s refusesUnmanagedLaunch={caps.get('refusesUnmanagedLaunch')}")

    time.sleep(1.5)
    after = state()
    print('after: ', after)
    quiet = after == before
    results.append(quiet)
    print(('PASS' if quiet else 'FAIL') + ' no process, no listener, no stage config dir, %ProgramData%\\Sunshine unchanged')
    for f in tmp.iterdir():
        f.unlink()
    tmp.rmdir()
    print(f'{sum(results)}/{len(results)} launch-gate checks passed')
    return 0 if all(results) else 1


if __name__ == '__main__':
    sys.exit(main())
