#!/usr/bin/env python3
"""Offline tests only. Never executes an upstream tool or performs Git network I/O."""
import importlib.util
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest import mock

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("source_audit", HERE / "source_audit.py")
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)


class SourceAuditTests(unittest.TestCase):
    def test_lock_allowlist_and_gitlinks(self):
        lock = json.loads((HERE / "upstream-lock.json").read_text(encoding="utf-8"))
        self.assertEqual([(r["id"], r["url"], r["commit"]) for r in lock["sources"]],
                         [(r[0], r[1], r[2]) for r in audit.SPECS])
        self.assertEqual(lock["buildPrerequisites"], audit.BUILD_PREREQUISITES)
        self.assertEqual(lock["supplementaryEvidence"], audit.SUPPLEMENTARY_EVIDENCE)
        for dependency in audit.SUPPLEMENTARY_EVIDENCE.values():
            for name, digest in dependency["files"].items():
                self.assertEqual(audit.raw_evidence(HERE / name)["sha256"], digest)
        self.assertEqual(sum(len(r["gitlinks"]) for r in lock["sources"]), 11)
        self.assertEqual(sum(len(r["evidence"]) for r in lock["sources"]), 46)
        self.assertTrue(all(not r["stableReleaseSelected"] for r in lock["sources"]))
        self.assertTrue(all(not g["initialized"] for r in lock["sources"] for g in r["gitlinks"]))

    def test_default_validation_is_offline_and_complete(self):
        lock = json.loads((HERE / "upstream-lock.json").read_text(encoding="utf-8"))
        real_git = audit.git
        calls = []

        def only_read(path, *args):
            calls.append(args)
            self.assertNotIn(args[0], ("fetch", "clone", "pull", "checkout", "submodule"))
            return real_git(path, *args)

        with mock.patch.object(audit, "git", side_effect=only_read):
            results = audit.validate(lock, audit.ROOT / "tools/upstream-readonly")
        self.assertEqual(len(results), 5)
        self.assertTrue(all(row["status"] == "PASS" for row in results), results)
        self.assertTrue(calls)

    def test_reproduce_never_overwrites_even_empty_directory(self):
        with tempfile.TemporaryDirectory(prefix="audit-test-", dir=HERE) as directory:
            with mock.patch.object(audit, "git") as git:
                with self.assertRaisesRegex(RuntimeError, "must NOT exist"):
                    audit.reproduce({"sources": []}, Path(directory))
                git.assert_not_called()
                self.assertEqual(list(Path(directory).iterdir()), [])

    def test_capture_never_overwrites_existing_lock(self):
        with mock.patch.object(audit, "git") as git:
            with self.assertRaisesRegex(RuntimeError, "replace existing lock"):
                audit.capture(audit.ROOT / "tools/upstream-readonly", HERE / "upstream-lock.json")
            git.assert_not_called()

    def test_git_executor_disables_prompts_and_credentials(self):
        process = mock.Mock(returncode=0, stdout="ok\n", stderr="")
        with mock.patch.object(audit.subprocess, "run", return_value=process) as run:
            self.assertEqual(audit.git(None, "rev-parse", "--version"), "ok")
        args, kwargs = run.call_args
        self.assertEqual(args[0][0], "git")
        self.assertIn("credential.helper=", args[0])
        self.assertIn("submodule.recurse=false", args[0])
        self.assertEqual(kwargs["env"]["GIT_TERMINAL_PROMPT"], "0")
        self.assertFalse(kwargs.get("shell", False))

    def test_report_links_and_line_bounds(self):
        text = (HERE / "P0-AUDIT.md").read_text(encoding="utf-8")
        self.assertLessEqual(len(text.splitlines()), 280)
        definitions = dict(re.findall(r"^\[([^]]+)\]: <([^>]+)>$", text, re.M))
        self.assertGreaterEqual(len(definitions), 50)
        for reference in re.findall(r"\]\[([^]]+)\]", text):
            self.assertIn(reference, definitions)
        local = re.findall(r"(?:\]\(|: )<([^>]+)>", text)
        for target in local:
            if target.startswith(("http:", "https:")):
                continue
            file_name, _, fragment = target.partition("#")
            path = audit.ROOT / file_name
            self.assertTrue(path.is_file(), target)
            if fragment:
                bound = re.fullmatch(r"L(\d+)(?:-L(\d+))?", fragment)
                self.assertIsNotNone(bound, target)
                start = int(bound.group(1))
                end = int(bound.group(2) or start)
                count = audit.raw_evidence(path)["lineCount"]
                self.assertTrue(1 <= start <= end <= count, (target, count))

    def test_adapter_stays_gated_and_secrets_are_references(self):
        contract = json.loads((HERE / "adapter-contract.json").read_text(encoding="utf-8"))
        self.assertFalse(contract["upstreamRuntimeExecuted"])
        self.assertFalse(contract["records"]["OwnedLaunchPlan"]["launchAllowed"])
        self.assertFalse(contract["records"]["VirtualDisplayLease"]["installAllowed"])
        self.assertFalse(contract["records"]["VirtualDisplayLease"]["controlAllowed"])
        self.assertTrue(contract["policy"]["noExistingSecrets"])
        self.assertTrue(contract["policy"]["noTailscaleMutations"])
        routes = {r["path"] for r in contract["upstreamAdminRoutes"]}
        self.assertIn("/api/clients/unpair", routes)
        self.assertNotIn("/api/unpair", routes)

    def test_utf16_inf_transcription_preserves_lines(self):
        original = audit.ROOT / "tools/upstream-readonly/VDD/Virtual Display Driver (HDR)/MttVDD/MttVDD.inf"
        normalized = HERE / "VDD-MttVDD.inf.utf8.txt"
        self.assertEqual(original.read_bytes().decode("utf-16").splitlines(),
                         normalized.read_text(encoding="utf-8").splitlines())


if __name__ == "__main__":
    unittest.main(verbosity=2)
