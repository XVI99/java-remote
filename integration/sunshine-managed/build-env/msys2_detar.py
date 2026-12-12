"""Decompress the verified MSYS2 base tar.xz with Python's stdlib so Windows tar.exe (no xz filter) can unpack it."""
import lzma, shutil, sys, time
import os
from pathlib import Path

DEV = Path(os.environ.get("JRC_TOOLS_DIR") or Path(os.environ.get("LOCALAPPDATA", Path.home())) / "giantsRemote-build")

archive = (DEV / '_downloads/msys2-base-x86_64-20261120.tar.xz')
plain = archive.with_suffix('')  # .tar
started = time.time()
with lzma.open(archive, 'rb') as source, open(plain, 'wb') as target:
    shutil.copyfileobj(source, target, length=8 * 1024 * 1024)
print(f'PASS decompressed {plain.stat().st_size} bytes in {time.time() - started:.1f}s -> {plain}')
