param([switch]$WithNetwork)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$classes = Join-Path $root 'build\classes'
$dist = Join-Path $root 'build\legacy'
New-Item -ItemType Directory -Force $classes,$dist | Out-Null
$sources = @(Get-ChildItem (Join-Path $root 'src\main\java\localremote') -Filter '*.java' | ForEach-Object FullName)
$jna = Join-Path $root 'lib\jna-5.17.0.jar'
if (-not (Test-Path $jna)) { throw 'Missing lib\jna-5.17.0.jar (needed for the real Windows cursor).' }
& javac -encoding UTF-8 --release 17 -cp $jna -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw 'Java compilation failed.' }
Copy-Item (Join-Path $root 'src\main\resources\web') -Destination $classes -Recurse -Force
# Fat jar: JNA is needed at runtime for the real Windows cursor. Extracting it keeps the
# single-file `java -jar` launch working (an external -cp would break run.ps1 and the worker).
Push-Location $classes
try {
    & jar xf $jna
    if ($LASTEXITCODE -ne 0) { throw 'JNA extraction failed.' }
} finally { Pop-Location }
& jar --create --file (Join-Path $dist 'java-remote.jar') --main-class localremote.RemoteServer -C $classes .
if ($LASTEXITCODE -ne 0) { throw 'JAR packaging failed (is the app still running and holding the jar?).' }
Write-Host ('Build OK: ' + (Join-Path $dist 'java-remote.jar'))
if ($WithNetwork) {
    & (Join-Path $root 'network-helper\build.ps1')
    if ($LASTEXITCODE -ne 0) { throw 'Network helper build failed.' }
}
