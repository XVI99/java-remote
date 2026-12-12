"""Prepare the legacy offline archive from allowlisted sources and reviewed binaries."""
import hashlib
import io
from pathlib import Path
import runpy
import zipfile

ROOT = Path(__file__).resolve().parent
checks = runpy.run_path(str(ROOT / "packaging/check_public.py"))
SOURCE_TYPES = {".java", ".html", ".css", ".js", ".py", ".cjs"}
HELPER = ("go.mod", "go.sum", "main.go", "edge.go", "edge_test.go", "build.ps1",
          "notices.ps1", "linked-modules.txt", "AUDIT.md")
EXTRA = ("build.ps1", "run.ps1", "test.ps1", "README.md", "TESTING.md", ".gitignore",
         "package_release.py", "packaging/check_public.py", "THIRD-PARTY-NOTICES.md",
         "lib/jna-5.17.0.jar", "build/legacy/java-remote.jar")


def entries():
    known = checks["git"]("ls-files", "-co", "--exclude-standard", "-z", "--", "src", "tests")
    files = {name for name in known.decode().split("\0") if Path(name).suffix in SOURCE_TYPES}
    files.update(EXTRA)
    for name in HELPER:
        if (ROOT / "network-helper" / name).is_file():
            files.add("network-helper/" + name)
    if (ROOT / "build/legacy/network-helper.exe").is_file():
        files.add("build/legacy/network-helper.exe")
    return sorted(files)


def main():
    review = checks["Review"]()
    # Keep local diagnostics, runtime state and accidental build-tree additions out.
    names = entries()
    payload = io.BytesIO()
    with zipfile.ZipFile(payload, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name in names:
            path = ROOT / name
            if not path.is_file() or path.resolve() != path or path.is_symlink():
                raise ValueError("A required path is missing or redirected")
            data = path.read_bytes()
            review.inspect(name, data, source=not name.startswith("build/"))
            if review.problems:
                raise ValueError("Legacy archive blocked by privacy review " + repr(review.problems[:5]))
            archive.writestr(name, data)
    with zipfile.ZipFile(payload) as archive:
        if archive.testzip() is not None or "build/legacy/java-remote.jar" not in archive.namelist():
            raise ValueError("Incomplete legacy archive")
    path = ROOT / "build/legacy/java-remote-selfuse.zip"
    path.write_bytes(payload.getvalue())
    print(f"Legacy archive {path.name}, {len(names)} entries")
    print("SHA256", hashlib.sha256(payload.getvalue()).hexdigest())


if __name__ == "__main__":
    main()
