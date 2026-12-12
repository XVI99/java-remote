"""Fail closed before sharing a source snapshot or an application.

Use only local data. Never print a matched value, a user path or a file's contents.
This complements an allowlisted export and human review, it is not a secret vault.
"""
import argparse
import hashlib
import io
import os
from pathlib import Path, PurePosixPath
import re
import stat
import struct
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
STATE = {
    "sunshine-esm-stats.json", "sunshine-state.json", "manager-admin.dpapi", "account-scope.txt",
    "sunshine_state.json", "sunshine.conf", "credentials.json", "moonlight.conf",
    "moonlight.ini", "javaremoteclient.ini", "accounts.json", "devices.json",
    "state.json", "peers.json", "client.pem", "server.pem", ".env", "id_rsa", "id_ed25519",
    ".netrc", "_netrc", ".npmrc", "auth.json", "cookies.txt", "tailscaled.state",
    "desktop-login.properties", "device.json", "self.json", "jrc-instance.json",
    "restore-ticket.json", "restored.json", "watching.json", "workbench.lock",
    "device-id.txt", "jrc-process.lock", "task.xml",
}
SUFFIX = {".tmp", ".part", ".dpapi", ".pfx", ".key", ".pem", ".p12", ".cer", ".crt", ".jks", ".keystore",
          ".mobileprovision", ".log", ".etl", ".pcap", ".pcapng", ".dmp", ".pdb",
          ".db", ".sqlite", ".sqlite3", ".rdp", ".har", ".ini", ".apk", ".aab", ".msi",
          ".heic", ".mov", ".mp4", ".7z", ".rar", ".bak", ".zip", ".ipa", ".patch~"}
RULES = (
    (b"-----BEGIN " + rb"(?:OPENSSH |RSA |EC |ENCRYPTED |DSA )?PRIVATE KEY-----", "private key"),
    (rb"(?:github_pat_[A-Za-z0-9_]{28,}|gh[pousr]_[A-Za-z0-9]{30,}|tskey-[a-z]+-[A-Za-z0-9_-]{15,}|AKIA[A-Z0-9]{16}|sk-[A-Za-z0-9_-]{32,})", "credential"),
    (rb"(?i)https?://[^/\s:@]{1,64}:[^/\s@]{1,100}@", "URL credentials"),
    (rb"(?i)\b[a-z]:[\\/]+users[\\/]+(?!(?:public|tester|default|runneradmin|runner)(?:[\\/]|$))[^\\/\s:<>{}]+[\\/]", "user directory"),
    (rb"(?i)\b[a-z0-9.-]+\.[a-z0-9-]+\.ts\.net\b", "private DNS name"),
    (rb"\b(?:LAPTOP|DESKTOP)-(?=[A-Z0-9]{7,11}\b)(?=[A-Z]*\d)[A-Z0-9]+\b", "device identifier"),
    (rb"(?<![0-9A-Za-z_.])1[3-9]\d{9}(?![0-9A-Za-z_.])", "possible phone number"),
)
RULES = [(re.compile(pattern), label) for pattern, label in RULES]
WIDE_TOKENS = tuple(s.encode("utf-16le") for s in (
    "github_pat_", "ghp_", "gho_", "ghu_", "ghs_", "ghr_", "tskey-", "AKIA", "sk-"
))
# Stay inside a contiguous UTF-16 string. Dropping every NUL would join
# unrelated tokens, e.g. native codec tables and Qt's locale data.
WIDE_CANDIDATE = re.compile(
    rb"(?<!(?:[A-Za-z0-9_]\x00){2})(?:" + b"|".join(map(re.escape, WIDE_TOKENS)) +
    rb")(?:[A-Za-z0-9_-]\x00){15,}")
CGNAT = re.compile(rb"(?<!\d)(?<!\d\.)100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}(?!\d|\.\d)")


# Only these repeatable test peers may be present in tests. The other two
# ranges exercise upper-bound and non-default CGNAT subnet handling.
TEST_PEERS = {("100." + tail).encode() for tail in (
    "64.0.1", "64.0.2", "64.0.10", "64.0.23", "64.2.2", "64.2.3", "64.2.11",
    "64.2.12", "64.2.13", "64.2.14", "64.3.100", "64.5.10", "64.5.21", "64.5.22",
    "64.5.23", "64.50.1", "64.50.2", "65.0.1", "65.3.5", "127.0.1", "127.1.2",
)}
TEST_PEERS.update(f"100.64.9.{n}".encode() for n in range(1, 16))


# Go packs adjacent constant strings without NULs. The pinned legacy helper
# contains an OAuth *prefix* next to another prefix, and "disk-..." settings.
# Allow only these exact compiler concatenations, never a key family or file.
HELPER_CONSTANTS = {
    "3cd9184270cfc955a1afa8fd205753cbd54efe3d0eabc99cd8c570b7e1113087",
    "253552c9ea534bbb919e9947383d46007ae18e6e857c2d6cd2b607a4dc151687",
}


def git(*args, payload=None):
    # Never fetch private objects or substitute locally replaced history.
    env = dict(os.environ, GIT_NO_LAZY_FETCH="1", GIT_TERMINAL_PROMPT="0")
    return subprocess.check_output(["git", "--no-replace-objects", *args], cwd=ROOT,
                                   env=env, input=payload, stderr=subprocess.PIPE)


def blobs(entries):
    # One Git process per batch instead of one per file on Windows.
    for start in range(0, len(entries), 32):
        batch = entries[start:start + 32]
        ids = b"".join(oid.encode("ascii") + b"\n" for _, oid in batch)
        stream = io.BytesIO(git("cat-file", "--batch", payload=ids))
        for name, oid in batch:
            header = stream.readline().split()
            if len(header) != 3 or header[:2] != [oid.encode("ascii"), b"blob"]:
                raise ValueError("Expected local source blob")
            data = stream.read(int(header[2]))
            if stream.read(1) != b"\n":
                raise ValueError("Incomplete local source blob")
            yield name, data


def local_markers():
    paths = [str(ROOT), str(Path.home()), os.environ.get("JRC_TOOLS_DIR", "")]
    values = set()
    for path in paths:
        if len(path) < 6:
            continue
        for sep in ("\\", "/", "\\\\"):
            values.add(path.replace("\\", sep).lower())
    for key in ("COMPUTERNAME", "USERNAME"):
        v = os.environ.get(key, "").lower()
        if len(v) >= 5 and v not in {"admin", "administrator", "default", "runner", "runneradmin", "developer", "public", "build", "tests"}:
            values.add(v)
    return {item.encode(enc) for item in values for enc in ("utf-8", "utf-16le")}


class Review:
    def __init__(self):
        self.markers = local_markers()
        self.total = 0
        self.problems = []

    def reject(self, name, reason):
        # Do not reprint sensitive filenames in CI. Only a stable, localizable identifier.
        ident = hashlib.sha256(name.encode()).hexdigest()[:12]
        self.problems.append((ident, reason))

    def inspect(self, name, data, source=False, nested=False):
        self.total += 1
        norm = name.replace("\\", "/")
        path = PurePosixPath(norm.casefold())
        # A harmless file may still disclose an address or credential in its name.
        encoded = norm.encode()
        if CGNAT.search(encoded) or any(rule.search(encoded) for rule, _ in RULES):
            self.reject(name, "private filename")
        if (not path.name or path.is_absolute() or ":" in norm or ".." in path.parts or
                path.name in STATE or path.name.startswith((".env.", "uuyc_", "codex-clipboard-")) or
                path.match("profile-*.txt") or path.suffix in SUFFIX or set(path.parts) & {".git", ".ssh", "xcuserdata", "profiles", "screenshots", "captures", "backups", "diagnostics", "logs"}):
            self.reject(name, "unexpected private file")
        if source and not nested and (path.suffix in {".exe", ".dll", ".dylib", ".so", ".obj", ".class"} or
                       path.parts[0] in {"build", "dist", "tools", "analysis", "private-backups"}):
            self.reject(name, "non-source file")
        if not source and not nested and (norm.lower().startswith(("client/javaremote/", "sunshine/config/", "client/giantsremote/")) or
                                          path.name == "apps.json" and str(path) != "sunshine/assets/apps.json"):
            self.reject(name, "runtime state")
        low = data.lower()
        if any(token in low or token in norm.lower().encode() for token in self.markers):
            self.reject(name, "local identifier or absolute path")
        if path.suffix == ".jar" and not nested:
            self.archive(io.BytesIO(data), source=source, nested=True)
            return
        # Long vendor binaries contain numeric and schema literals. Scan these for
        # local markers and key material. Apply text heuristics to actual text.
        binary = b"\x00" in data[:8192]
        text = data
        if data.startswith((b"\xff\xfe", b"\xfe\xff")):
            text = data.decode("utf-16").encode()
            binary = False
        elif (binary and path.suffix in {".json", ".txt", ".xml", ".md", ".config", ".ps1", ".cfg", ".csv"}
              and data[1:256:2].count(0) > min(len(data)//3, 85)):
            text = data.decode("utf-16le", "replace").encode()
            binary = False
        if binary:
            # Compiled constants can retain identifiers even after the source is clean.
            if b"100." in data or b"1\x000\x000\x00.\x00" in data:
                values = CGNAT.findall(data)
                if b"1\x000\x000\x00.\x00" in data:
                    values.extend(CGNAT.findall(data.replace(b"\0", b"")))
                for ip in values:
                    if ip == b"100.64.0." + b"0":
                        continue
                    if path.name == "network-helper.exe" and ip == b"100.115.92." + b"0":
                        continue
                    self.reject(name, "embedded Tailscale address")
                    break
            if b"-----begin " in low and re.search(rb"-----BEGIN (?:OPENSSH |RSA |EC |ENCRYPTED |DSA )?PRIVATE KEY-----\s+[A-Za-z0-9+/]{32}", data):
                self.reject(name, "private key")
            # Native Windows and managed resources also store strings as UTF-16.
            for match in RULES[1][0].finditer(data):
                if (path.name == "network-helper.exe" and
                        hashlib.sha256(match.group()).hexdigest() in HELPER_CONSTANTS):
                    continue
                self.reject(name, "credential")
                break
            if any(prefix in data for prefix in WIDE_TOKENS):
                if any(RULES[1][0].match(m.group()[::2]) for m in WIDE_CANDIDATE.finditer(data)):
                    self.reject(name, "credential")
            if b"p\x00r\x00i\x00v\x00a\x00t\x00e\x00 \x00k\x00e\x00y\x00" in low:
                if re.search(rb"PRIVATE KEY-----\s+[A-Za-z0-9+/]{32}", data.replace(b"\0", b"")):
                    self.reject(name, "private key")
            return
        fixture = source and (any(s in path.parts for s in ("test", "tests", "verification")) or
                              path.stem.endswith(("_test", "test")))
        # Only the explicit, public test literals used by the validation suite.
        scrubbed = text.replace(b"java-remote-test.example.ts.net", b"")
        # The locked SDL2 header contains a Windows example in API documentation.
        # Any edit to that header re-enables the ordinary path check.
        if (source and str(path) == "libs/sdl2/include/sdl_filesystem.h" and
                hashlib.sha256(text.replace(b"\r\n", b"\n")).hexdigest() ==
                "143bd98e4acda913643018d7299c7e7b9716e000fadc9235f85a5cb465b4b2f2"):
            scrubbed = RULES[3][0].sub(b"", scrubbed, count=1)
        if fixture:
            for literal in (b"http://" + b"u:p@", b"http://" + b"user:password@", b"host.tail" + b".ts.net",
                            b"A.tail" + b".ts.net", b"java-remote-test.tail123" + b".ts.net"):
                scrubbed = scrubbed.replace(literal, b"")
            scrubbed = re.sub(rb"(?i)[a-z]:[\\/]+users[\\/]+test(?:er)?[\\/]+", b"", scrubbed)
        for regex, label in RULES:
            if regex.search(scrubbed):
                self.reject(name, label)
        # Fixtures also construct InetAddress values from byte tuples, or
        # refer to literal dotted addresses inside test regexes.
        normalized = text.replace(b"\\.", b".")
        # The pinned Reed-Solomon field table contains long byte sequences.
        # Skip tuple synthesis for that exact file, still check literal addresses.
        field_table = (source and str(path) == "moonlight-common/moonlight-common-c/nanors/deps/obl/gf2_8_tables.h"
                       and hashlib.sha256(text.replace(b"\r\n", b"\n")).hexdigest() ==
                       "ed4480ba7cb72217724b24ae2cb51c58c74a10456bb0d7c8317f9a5e613a31db")
        if not field_table:
            normalized = re.sub(rb"(?<!\d)100\s*,\s*(\d{2,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})(?!\d)",
                                rb"100.\1.\2.\3", normalized)
        for ip in CGNAT.findall(normalized):
            if ip == b"100.64.0." + b"0" or (fixture and ip in TEST_PEERS):
                continue
            if path.name == "localaccess.hpp" and ip == b"100.64.0." + b"23" and b"JRC_WORKBENCH_VERIFY" in data:
                continue
            self.reject(name, "Tailscale address")
            break

    def archive(self, handle, source=False, nested=False):
        seen = set()
        with zipfile.ZipFile(handle) as z:
            for item in z.infolist():
                name = item.filename.replace("\\", "/")
                if name.casefold() in seen or stat.S_ISLNK(item.external_attr >> 16):
                    self.reject(name, "duplicate or link")
                seen.add(name.casefold())
                if not item.is_dir():
                    self.inspect(name, z.read(item), source, nested)

    def folder(self, root):
        prefix = "Sunshine/" if (root / "jrc-managed-build.json").is_file() and (root / "sunshine.exe").is_file() else ""
        for file in root.rglob("*"):
            name = prefix + file.relative_to(root).as_posix()
            props = file.lstat()
            if file.is_symlink() or getattr(props, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
                self.reject(name, "redirected file")
            elif file.is_file():
                self.inspect(name, file.read_bytes())

    def source_file(self, name, data):
        # Source-control images are brand assets only. A random PNG may be a
        # screenshot with account details even when its filename is harmless.
        path = PurePosixPath(name.casefold())
        if (path.suffix in {".png", ".jpg", ".jpeg", ".bmp", ".gif", ".ico", ".tiff", ".webp", ".avif"} and
                str(path) not in {"packaging/assets/app-icon.png", "packaging/assets/javaremote.ico"}):
            self.reject(name, "unreviewed image")
        self.inspect(name, data, source=True)

    def repository(self):
        for entry in git("ls-files", "-co", "--exclude-standard", "-z").decode().split("\0"):
            if not entry:
                continue
            file = ROOT / entry
            if file.is_symlink() or (file.exists() and getattr(file.lstat(), "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT):
                self.reject(entry, "source link")
            elif file.is_file():
                self.source_file(entry, file.read_bytes())

    def history(self, ref):
        if git("rev-parse", "--is-shallow-repository").strip() != b"false":
            raise ValueError("History review needs a complete local clone")
        tip = git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}").strip().decode()
        records = git("log", "--no-color", "--no-decorate", "--no-show-signature", "-z",
                      "--format=%H%x00%ae%x00%ce%x00%an <%ae>%n%cn <%ce>%n%B", tip, "--").split(b"\0")
        if records.pop() or not records or len(records) % 4:
            raise ValueError("Incomplete local commit metadata")
        seen = set()
        for offset in range(0, len(records), 4):
            oid, author, committer, message = records[offset:offset + 4]
            name = "commit-" + oid.decode("ascii")
            self.inspect(name, message)
            for email in {author, committer}:
                domain = email.lower().rpartition(b"@")[2]
                if domain not in (b"users.noreply.github.com", b"noreply.github.com",
                                  b"example.com", b"example.org", b"example.net") and not domain.endswith(b".invalid"):
                    self.reject(name, "review commit email")
            self.tree(oid.decode("ascii"), seen)

    def tree(self, ref, seen=None):
        entries = []
        for raw in git("ls-tree", "-rz", ref, "--").split(b"\0"):
            if not raw:
                continue
            if seen is not None:
                if raw in seen:
                    continue
                seen.add(raw)  # identical contents under a different path must be rechecked
            fields, name = raw.decode().split("\t", 1)
            mode, kind, oid = fields.split()
            if mode not in ("100644", "100755") or kind != "blob":
                self.reject(name, "source link or submodule")
            else:
                entries.append((name, oid))
        for name, data in blobs(entries):
            self.source_file(name, data)

    def index(self):
        # Read staged blobs without writing a tree or changing any user files.
        entries = []
        for raw in git("ls-files", "--stage", "-z").split(b"\0"):
            if not raw:
                continue
            fields, name = raw.decode().split("\t", 1)
            mode, oid, stage = fields.split()
            if stage != "0" or mode not in ("100644", "100755"):
                self.reject(name, "conflict, source link or submodule")
            else:
                entries.append((name, oid))
        for name, data in blobs(entries):
            self.source_file(name, data)

    def windows(self, path):
        raw = path.read_bytes()
        offset = raw.index(b"PK\x03\x04")
        size = struct.unpack_from("<I", raw, offset - 4)[0]
        payload = raw[offset:offset + size]
        if len(payload) != size or hashlib.sha256(payload).hexdigest().encode("utf-16le") not in raw:
            raise ValueError("invalid payload")
        self.inspect(path.name, raw[:offset] + raw[offset + size:])
        self.archive(io.BytesIO(payload))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repository", action="store_true")
    parser.add_argument("--tree")
    parser.add_argument("--history", metavar="REF", help="review reachable snapshots and commit metadata")
    parser.add_argument("--index", action="store_true")
    parser.add_argument("--windows", type=Path)
    parser.add_argument("--image", type=Path)
    parser.add_argument("--archive", type=Path)
    opts = parser.parse_args()
    review = Review()
    if opts.repository:
        review.repository()
    if opts.index:
        review.index()
    if opts.tree:
        ref = git("rev-parse", "--verify", "--end-of-options", opts.tree + "^{tree}")
        review.tree(ref.decode("ascii").strip())
    if opts.history:
        review.history(opts.history)
    if opts.image:
        if not opts.image.is_dir():
            raise ValueError("image is missing")
        review.folder(opts.image)
    if opts.windows:
        review.windows(opts.windows)
    if opts.archive:
        review.archive(opts.archive)
    if review.total == 0:
        parser.error("empty snapshot")
    if review.problems:
        for marker, reason in review.problems[:20]:
            print(f"Blocked {marker} ({reason})", file=sys.stderr)
        print(f"Blocked {len(review.problems)} finding(s) in {review.total} entries.", file=sys.stderr)
        return 1
    print(f"PASS privacy review of {review.total} entries.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile, struct.error):
        sys.exit("Privacy review incomplete. Check local input, revision and full history.")
