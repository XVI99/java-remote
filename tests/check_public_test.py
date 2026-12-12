"""Privacy checks use fabricated values only, with no network or user profile reads."""
import hashlib
import io
import os
import subprocess
from pathlib import Path
import runpy
import stat
import tempfile
import unittest
from unittest.mock import patch
import zipfile


ROOT = Path(__file__).resolve().parents[1]
Review = runpy.run_path(str(ROOT / "packaging/check_public.py"))["Review"]


class PublicationTests(unittest.TestCase):
    def blocked(self, name, data=b"", source=False):
        review = Review()
        review.inspect(name, data, source)
        self.assertTrue(review.problems)
        # Errors must not echo individual names or matched strings.
        ident = hashlib.sha256(name.encode()).hexdigest()[:12]
        self.assertTrue(all(x == ident for x, _ in review.problems))

    def test_device_state_and_archives(self):
        for name in ("Client/giantsRemote/peers.json", "Sunshine/config/apps.json",
                     "sunshine-esm-stats.json", "profile.mobileprovision", "vendor.apk",
                     "Screenshots/image.png", "../private.json", ".env.local", "uuyc_test.bin"):
            with self.subTest(name=name):
                self.blocked(name)

    def test_saved_sessions_and_sign_in(self):
        for name in ("account.dpapi", "authorization.dpapi", "physical-selection.dpapi",
                     "desktop-login.properties", "device.json", "jrc-instance.json",
                     "device-id.txt", "profile-account.txt", "jrc-process.lock", "task.xml",
                     ".account-sample.tmp", "item.part",
                     "restore-ticket.json", "restored.json", "watching.json", "self.json"):
            with self.subTest(name=name):
                self.blocked("data/" + name)

    def test_peers_in_tests_and_compiled_constants(self):
        peer = b"100." + b"72.31.99"
        self.blocked("tests/example.java", peer, True)
        self.blocked("tests/literal.java", b"address(" + peer.replace(b".", b", ") + b")", True)
        self.blocked("tests/escaped.js", peer.replace(b".", b"\\."), True)
        self.blocked("moonlight-common/moonlight-common-c/nanors/deps/obl/gf2_8_tables.h",
                     peer.replace(b".", b", "), True)
        self.blocked("test/" + peer.decode() + ".txt", b"", True)
        self.blocked("client.exe", b"MZ\x00" + peer)
        self.blocked("client.exe", b"MZ\x00" + peer.decode().encode("utf-16le"))
        self.blocked("snapshot.json", peer.decode().encode("utf-16"))
        self.blocked("snapshot.txt", peer.decode().encode("utf-16le"))
        example = b"100." + b"64.0.1"
        safe = Review()
        safe.inspect("tests/fixture.java", example, source=True)
        self.assertFalse(safe.problems)
        self.blocked("production.java", example, source=True)

    def test_redact_credentials(self):
        token = b"ghp_" + b"x" * 36
        self.blocked("file.ps1", token)
        self.blocked("network-helper.exe", b"\0" + token)
        self.blocked("client.dll", b"MZ\0" + token.decode().encode("utf-16le"))
        self.blocked("client.dll", b"MZ\0" + ("tskey-" + "auth-" + "x" * 32).encode("utf-16le"))
        self.blocked("note.md", b"https" + b"://fake:example@local.invalid")
        self.blocked("source.java", b"-----BEGIN " + b"PRIVATE KEY-----")
        self.blocked("example", b"fixture.example" + b".ts.net")
        self.blocked("example", b"DESKTOP-" + b"ABC1DEF")
        self.blocked("example", b"C:" + b"/Users/" + b"MockOwner/secret")
        self.blocked("account.txt", b"139" + b"00000000")

    def test_separate_native_constants_do_not_make_a_token(self):
        review = Review()
        for sample in ("task-" + "a" * 48, "sk-\0" + "b" * 36, "ghp_\0" + "c" * 48):
            review.inspect("library.dll", b"MZ\0" + sample.encode("utf-16le"))
        self.assertFalse(review.problems)

    def test_screenshots_not_allowed_in_source(self):
        review = Review()
        review.source_file("packaging/assets/app-icon.png", b"brand")
        self.assertFalse(review.problems)
        review.source_file("docs/example.png", b"image")
        self.assertEqual(review.problems[0][1], "unreviewed image")

    def test_nested_jar(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as output:
            output.writestr("secrets.key", b"x")
        review = Review()
        review.inspect("desktop.jar", buf.getvalue())
        self.assertEqual(review.problems[0][1], "unexpected private file")

    def test_symlinks_and_duplicate_paths(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as output:
            link = zipfile.ZipInfo("shortcut")
            link.create_system = 3
            link.external_attr = (stat.S_IFLNK | 0o777) << 16
            output.writestr(link, "outside")
            output.writestr("Files/readme", "ok")
            output.writestr("files/Readme", "ok")
        review = Review()
        review.archive(buf)
        self.assertEqual([r for _, r in review.problems], ["duplicate or link"] * 2)

    def test_history_sees_deleted_secrets_and_commit_metadata(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
            env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                       GIT_AUTHOR_NAME="Tester", GIT_COMMITTER_NAME="Tester",
                       GIT_AUTHOR_EMAIL="tester@example.invalid", GIT_COMMITTER_EMAIL="tester@example.invalid")

            def command(*args, data=b""):
                return subprocess.check_output(["git", *args], cwd=root, input=data).strip()

            with patch.dict(os.environ, env, clear=True), patch.dict(Review.history.__globals__, ROOT=root):
                command("init", "--quiet")
                peer = b"100." + b"74.43.21"
                bad = command("hash-object", "-w", "--stdin", data=peer)
                safe = command("hash-object", "-w", "--stdin", data=b"hello")
                old = command("mktree", data=b"100644 blob " + bad + b"\tnote.txt\n100644 blob " +
                              safe + b"\taccount.dpapi\n").decode()
                new = command("mktree", data=b"100644 blob " + safe + b"\tnote.txt\n").decode()
                with patch.dict(os.environ, GIT_AUTHOR_EMAIL="person@private.test"):
                    parent = command("commit-tree", old, data=b"old " + peer).decode()
                tip = command("commit-tree", new, "-p", parent, data=b"latest").decode()
                latest = Review()
                latest.tree(tip)
                self.assertFalse(latest.problems)
                all_commits = Review()
                all_commits.history(tip)
                self.assertCountEqual([reason for _, reason in all_commits.problems],
                                      ["Tailscale address", "Tailscale address",
                                       "unexpected private file", "review commit email"])
                self.assertNotIn(peer.decode(), repr(all_commits.problems))
                command("read-tree", tip)
                index = Review()
                index.index()
                self.assertEqual((index.problems, index.total), ([], 1))
                (root / ".git" / "shallow").write_text(tip + "\n", encoding="ascii")
                with self.assertRaisesRegex(ValueError, "complete local clone"):
                    Review().history(tip)

    def test_reject_invalid_executable(self):
        with tempfile.TemporaryDirectory() as d:
            image = Path(d) / "test.exe"
            image.write_bytes(b"MZ\0\0\0\0PK\x03\x04")
            with self.assertRaises(ValueError):
                Review().windows(image)


if __name__ == "__main__":
    unittest.main()
