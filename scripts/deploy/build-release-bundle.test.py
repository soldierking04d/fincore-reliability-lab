#!/usr/bin/env python3
"""Local fixtures for packaging; never contacts GitHub or production."""

import hashlib
import importlib.util
import json
import os
from pathlib import Path
import stat
import tempfile
import unittest
from unittest.mock import patch
import warnings
import xml.etree.ElementTree as ET
import zipfile


SPEC = importlib.util.spec_from_file_location("release_bundle", Path(__file__).with_name("build-release-bundle.py"))
BUNDLE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BUNDLE)


class ReleaseBundleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="fincore-bundle-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / "fincore-reliability-lab"
        self.repo.mkdir()
        self.web = self.root / "web"
        self.web.mkdir()
        (self.web / "index.html").write_text('<script src="/_next/app.js"></script>')
        (self.web / "_next").mkdir()
        (self.web / "_next/app.js").write_text("export const revision = 'fixture';")
        (self.web / "operations").mkdir()
        (self.web / "operations/manual.md").write_text("Published manual fixture")
        self.application = self.root / "application"
        self.application.mkdir()
        with zipfile.ZipFile(self.application / "fincore.jar", "w") as jar:
            jar.writestr("BOOT-INF/classes/dev/fincore/FinCoreApplication.class", b"fixture")
        self.reports = self.root / "reports"
        self.reports.mkdir()
        for name in sorted(BUNDLE.REQUIRED_SUITES):
            suite = ET.Element("testsuite", name=name, tests="10", skipped="0", failures="0", errors="0")
            for index in range(10):
                ET.SubElement(suite, "testcase", name="case%d" % index)
            ET.ElementTree(suite).write(self.reports / ("TEST-" + name + ".xml"))
        self.runtime = self.root / "runtime"
        self.runtime.mkdir()
        self.evidence = {
            "bounded-http-load.json": {"httpRequests": 128, "completedTrades": 64, "httpRejected": 0,
                                       "fundDifferences": 0, "concurrency": 16, "reconciledAccounts": 256,
                                       "samples": [{"at": "2026-11-04T00:00:00Z"}]},
            "broker-recovery.json": {"status": "SETTLED", "balancedAssetTransactions": 2, "fundDifferences": 0},
            "database-restore.json": {"identical": True, "tables": {
                name: {"rows": 2, "digest": "b" * 32} for name in ("spot_delivery", "ledger_transaction")}},
            "kafka-volume-migration.json": {"verified": True, "ownershipRepairVerified": True,
                                            "originalMessages": 10, "restoredCommittedOffset": 5, "finalEndOffset": 11},
        }
        self.write_evidence()
        (self.repo / "scripts/deploy").mkdir(parents=True)
        (self.repo / "scripts/deploy/Dockerfile.release").write_text("FROM fixture\nCOPY app.jar /app/app.jar\n")
        self.output = self.root / "release-bundle"
        self.env = {"GITHUB_REPOSITORY": BUNDLE.REPOSITORY, "GITHUB_SHA": "a" * 40,
                    "GITHUB_RUN_ID": "1234", "GITHUB_RUN_ATTEMPT": "2"}

    def write_evidence(self):
        for name, content in self.evidence.items():
            content.update(scope="isolated CI fixture", recordedAt="2026-11-04T00:00:00Z")
            (self.runtime / name).write_text(json.dumps(content))

    def build(self):
        with patch.dict(os.environ, self.env):
            BUNDLE.build_bundle(self.repo, self.application, self.reports, self.runtime, self.web, self.output)

    def source_archive(self, members):
        source = self.repo / "web"
        source.mkdir(exist_ok=True)
        archive = source / "fincore-demo-site-source.zip"
        hashes = {}
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(archive, "w") as zipped:
                for name, content, mode in members:
                    entry = zipfile.ZipInfo(name)
                    entry.external_attr = mode << 16
                    zipped.writestr(entry, content)
                    hashes[name] = hashlib.sha256(content).hexdigest()
        (source / "source-manifest.json").write_text(json.dumps({
            "sourceArchive": archive.name, "archiveSha256": BUNDLE.sha256(archive), "files": hashes,
        }))

    def test_complete_bundle_hashes_every_actual_input(self):
        self.build()
        release = BUNDLE.read_json(self.output / "release.json")
        self.assertEqual(release["backendCommit"], self.env["GITHUB_SHA"])
        self.assertEqual(release["frontendCommit"], self.env["GITHUB_SHA"])
        self.assertEqual(release["provenance"]["runAttempt"], 2)
        self.assertEqual(release["databaseVersion"], "10")
        self.assertEqual(release["tests"], {"total": len(BUNDLE.REQUIRED_SUITES) * 10, "failed": 0, "errors": 0, "skipped": 0})
        self.assertEqual(release["applicationSha256"], BUNDLE.sha256(self.output / "app.jar"))
        self.assertEqual(release["webAssets"]["operations/manual.md"], BUNDLE.sha256(self.web / "operations/manual.md"))
        files = BUNDLE.regular_files(self.output)
        sums = dict(line.split("  ", 1)[::-1] for line in (self.output / "SHA256SUMS").read_text().splitlines())
        self.assertEqual(set(sums), set(files) - {"SHA256SUMS"})
        for name, digest in sums.items():
            self.assertEqual(digest, BUNDLE.sha256(self.output / name), name)
        self.assertIn(".dockerignore", sums)
        self.assertNotIn("release.json", release["webAssets"])

    def test_runtime_json_cannot_assert_success_without_actual_results(self):
        self.evidence["bounded-http-load.json"]["completedTrades"] = 63
        self.write_evidence()
        with self.assertRaisesRegex(ValueError, "finite sample"):
            self.build()
        self.assertFalse(self.output.exists())

    def test_runtime_deployment_snapshot_cannot_be_bundled(self):
        (self.web / "deployment.json").write_text('{"status":"verified","frontendCommit":"old"}')
        with self.assertRaisesRegex(ValueError, "unexpected web release metadata"):
            self.build()
        self.assertFalse(self.output.exists())

    def test_empty_restored_ledger_is_rejected(self):
        self.evidence["database-restore.json"]["tables"]["ledger_transaction"]["rows"] = 0
        self.write_evidence()
        with self.assertRaisesRegex(ValueError, "ledger facts"):
            self.build()

    def test_missing_and_skipped_integration_tests_are_rejected(self):
        report = self.reports / "TEST-dev.fincore.SpotDeliveryKafkaIntegrationTest.xml"
        xml = ET.parse(report)
        xml.getroot().set("skipped", "1")
        ET.SubElement(xml.getroot().find("testcase"), "skipped")
        xml.write(report)
        with self.assertRaisesRegex(ValueError, "skipped or failed"):
            self.build()
        report.unlink()
        with self.assertRaisesRegex(ValueError, "missing integration suites"):
            self.build()

    def test_symlink_and_extra_application_are_rejected(self):
        (self.web / "linked").symlink_to(self.repo)
        with self.assertRaisesRegex(ValueError, "symbolic links"):
            self.build()
        (self.web / "linked").unlink()
        (self.application / "extra.jar").write_bytes(b"extra")
        with self.assertRaisesRegex(ValueError, "exactly one"):
            self.build()

    def test_extracts_verified_source_and_preserves_existing_destination(self):
        self.source_archive([("app/page.tsx", b"fixture", stat.S_IFREG | 0o644)])
        destination = self.root / "fincore-demo-site"
        BUNDLE.extract_source(self.repo, destination)
        self.assertEqual((destination / "app/page.tsx").read_bytes(), b"fixture")
        with self.assertRaisesRegex(ValueError, "already exists"):
            BUNDLE.extract_source(self.repo, destination)
        self.assertEqual((destination / "app/page.tsx").read_bytes(), b"fixture")

    def test_rejects_zip_traversal_links_and_duplicate_members(self):
        for members in (
            [("../outside", b"fixture", stat.S_IFREG | 0o644)],
            [("linked", b"/tmp", stat.S_IFLNK | 0o777)],
            [("same", b"one", stat.S_IFREG | 0o644), ("same", b"two", stat.S_IFREG | 0o644)],
        ):
            with self.subTest(members=members):
                self.source_archive(members)
                destination = self.root / "fincore-demo-site"
                with self.assertRaises(ValueError):
                    BUNDLE.extract_source(self.repo, destination)
                self.assertFalse(destination.exists())
                self.assertFalse((self.root / "outside").exists())

    def test_source_manifest_and_archive_must_match_exactly(self):
        self.source_archive([("app/page.tsx", b"fixture", stat.S_IFREG | 0o644)])
        path = self.repo / "web/source-manifest.json"
        manifest = BUNDLE.read_json(path)
        manifest["files"]["missing.txt"] = "c" * 64
        path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "file sets differ"):
            BUNDLE.extract_source(self.repo, self.root / "fincore-demo-site")


if __name__ == "__main__":
    unittest.main()
