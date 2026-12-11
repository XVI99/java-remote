"""Package only our own application/source/docs; never include UU samples or local secrets."""
import pathlib,zipfile,hashlib
ROOT=pathlib.Path(__file__).resolve().parent
files=[]
for folder in ('src','tests'):
    files.extend(p for p in (ROOT/folder).rglob('*') if p.is_file() and '__pycache__' not in p.parts)
# Network-helper source only: never package tools/ (downloaded Go SDK) or module cache.
helper=ROOT/'network-helper'
if helper.is_dir():
    for name in ('go.mod','go.sum','main.go','edge.go','edge_test.go','build.ps1','notices.ps1','linked-modules.txt','AUDIT.md'):
        p=helper/name
        if p.is_file():files.append(p)
files.extend(ROOT/p for p in ('build.ps1','run.ps1','test.ps1','README.md','TESTING.md','.gitignore','dist/java-remote.jar','build/http-smoke-result.json','package_release.py'))
if (ROOT/'THIRD-PARTY-NOTICES.md').is_file():files.append(ROOT/'THIRD-PARTY-NOTICES.md')
if (ROOT/'dist/network-helper.exe').is_file():files.append(ROOT/'dist/network-helper.exe')
path=ROOT/'java-remote-selfuse.zip'
with zipfile.ZipFile(path,'w',compression=zipfile.ZIP_DEFLATED) as z:
    for p in sorted(files):
        if not p.is_file():raise FileNotFoundError(p)
        z.write(p,p.relative_to(ROOT).as_posix())
with zipfile.ZipFile(path) as z:
    assert z.testzip() is None
    assert 'dist/java-remote.jar' in z.namelist()
    assert not any(n.startswith('tools/') for n in z.namelist()),'Go SDK must never be packaged'
print('ZIP:',path)
print('Files:',len(files),'Bytes:',path.stat().st_size)
print('SHA256:',hashlib.sha256(path.read_bytes()).hexdigest())
