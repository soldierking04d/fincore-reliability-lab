#!/usr/bin/env python3
"""只使用同一次 CI 已验收的输入构建完整前后端发行包。"""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import tempfile
import xml.etree.ElementTree as ET
import zipfile


REPOSITORY = "soldierking04d/fincore-reliability-lab"
REQUIRED_SUITES = {
    "dev.fincore." + name for name in (
        "DerivativesLabIntegrationTest", "SettlementIntegrationTest", "MatchingIntegrationTest",
        "TradingLifecycleIntegrationTest", "TradeReliabilityIntegrationTest", "FeeAggregationIntegrationTest",
        "LabScenarioIntegrationTest", "SpotFundsIntegrationTest", "SpotDeliveryKafkaIntegrationTest",
        "KafkaVolumeRecoveryIntegrationTest", "SettlementCorrectnessPostgresTest",
        "SpotDeliveryMetricsPostgresTest", "WebsitePageVisitPostgresTest", "ExchangeSandboxIntegrationTest",
    )
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "duplicate JSON key: " + key)
        result[key] = value
    return result


def read_json(path):
    def invalid_constant(value):
        raise ValueError("non-finite JSON number: " + value)
    value = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object,
                       parse_constant=invalid_constant)
    require(isinstance(value, dict), "expected JSON object: " + str(path))
    return value


def safe_relative(name):
    require(isinstance(name, str) and name and not any(ord(c) <= 32 for c in name),
            "invalid artifact path")
    require(not any(c in name for c in "\\:?#"), "ambiguous artifact path: " + name)
    path = PurePosixPath(name)
    require(not path.is_absolute() and all(part not in ("", ".", "..") for part in name.split("/")),
            "unsafe artifact path: " + name)
    require(path.as_posix() == name, "non-canonical artifact path: " + name)
    return path


def regular_files(directory):
    require(directory.is_dir() and not directory.is_symlink(), "missing input directory: " + str(directory))
    result = {}
    for path in sorted(directory.rglob("*")):
        require(not path.is_symlink(), "symbolic links are not release inputs: " + str(path))
        if path.is_dir():
            continue
        require(path.is_file(), "non-regular release input: " + str(path))
        name = path.relative_to(directory).as_posix()
        safe_relative(name)
        result[name] = path
    return result


def extract_source(repo, destination):
    manifest = read_json(repo / "web/source-manifest.json")
    archive = repo / "web/fincore-demo-site-source.zip"
    require(manifest.get("sourceArchive") == archive.name, "unexpected frontend source archive")
    require(sha256(archive) == manifest.get("archiveSha256"), "frontend source archive digest mismatch")
    expected = manifest.get("files")
    require(isinstance(expected, dict) and expected, "missing frontend file hashes")
    for name, digest in expected.items():
        safe_relative(name)
        require(isinstance(digest, str) and re.fullmatch(r"[0-9a-f]{64}", digest), "invalid source digest")
    require(not destination.exists() and not destination.is_symlink(),
            "frontend destination already exists; refusing to replace it: " + str(destination))
    require(destination.parent.is_dir(), "frontend destination parent is missing")
    with zipfile.ZipFile(archive) as source:
        entries = {}
        total = 0
        for entry in source.infolist():
            name = entry.filename[:-1] if entry.is_dir() else entry.filename
            safe_relative(name)
            require(entry.filename not in entries, "duplicate ZIP member: " + entry.filename)
            mode = entry.external_attr >> 16
            require(stat.S_IFMT(mode) in (0, stat.S_IFREG, stat.S_IFDIR), "non-regular ZIP member: " + name)
            require(not entry.flag_bits & 1, "encrypted frontend source is unsupported")
            total += entry.file_size
            require(entry.file_size <= 25 * 1024 * 1024 and total <= 100 * 1024 * 1024,
                    "frontend source exceeds extraction limit")
            entries[entry.filename] = entry
        files = {name: entry for name, entry in entries.items() if not entry.is_dir()}
        require(set(files) == set(expected), "frontend ZIP and manifest file sets differ")
        # 先核验整个归档，再写入源码或执行 npm，避免部分未验证的源码先运行。
        for name, entry in files.items():
            require(hashlib.sha256(source.read(entry)).hexdigest() == expected[name],
                    "frontend source file digest mismatch: " + name)
        staging = Path(tempfile.mkdtemp(prefix=".fincore-source-", dir=str(destination.parent)))
        try:
            for name, entry in files.items():
                target = staging / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(source.read(entry))
            staging.rename(destination)
        finally:
            if staging.exists():
                shutil.rmtree(staging)
    print("Verified and extracted %d frontend source files" % len(expected))


def test_summary(directory):
    files = regular_files(directory)
    reports = [path for name, path in files.items() if re.fullmatch(r"TEST-[^/]+\.xml", name)]
    require(reports, "missing Surefire test reports")
    totals = {"total": 0, "failed": 0, "errors": 0, "skipped": 0}
    suites = set()
    for report in reports:
        data = report.read_bytes()
        require(b"<!DOCTYPE" not in data and b"<!ENTITY" not in data, "XML declarations are prohibited")
        suite = ET.fromstring(data)
        name = suite.get("name")
        require(suite.tag == "testsuite" and name and name not in suites, "invalid or duplicate test suite")
        suites.add(name)
        counts = {}
        for key, attribute in (("total", "tests"), ("failed", "failures"), ("errors", "errors"), ("skipped", "skipped")):
            value = suite.get(attribute, "")
            require(re.fullmatch(r"[0-9]+", value) is not None, "invalid test count: " + str(report))
            counts[key] = int(value)
            totals[key] += int(value)
        cases = suite.findall("testcase")
        require(len(cases) == counts["total"], "test count does not match test cases: " + name)
        for key, tag in (("failed", "failure"), ("errors", "error"), ("skipped", "skipped")):
            require(sum(case.find(tag) is not None for case in cases) == counts[key],
                    "test result counts do not match test cases: " + name)
        require(counts["total"] > 0, "empty test suite: " + name)
        if name == "dev.fincore.SpotDeliveryKafkaIntegrationTest":
            require(counts["total"] >= 4, "missing Kafka/HTTP/recovery integration cases")
    require(REQUIRED_SUITES <= suites, "missing integration suites: " + ", ".join(sorted(REQUIRED_SUITES - suites)))
    require(totals["total"] >= 113 and all(totals[key] == 0 for key in ("failed", "errors", "skipped")),
            "incomplete, skipped or failed Java tests")
    return totals


def runtime_summary(directory):
    regular_files(directory)
    load = read_json(directory / "bounded-http-load.json")
    broker = read_json(directory / "broker-recovery.json")
    database = read_json(directory / "database-restore.json")
    kafka = read_json(directory / "kafka-volume-migration.json")
    for evidence in (load, broker, database, kafka):
        require(isinstance(evidence.get("scope"), str) and "isolated" in evidence["scope"],
                "runtime evidence must declare its isolated scope")
        require(isinstance(evidence.get("recordedAt"), str) and evidence["recordedAt"],
                "runtime evidence lacks recording time")
    require(all(type(load.get(key)) is int and load[key] == expected for key, expected in (
        ("httpRequests", 128), ("completedTrades", 64), ("httpRejected", 0),
        ("fundDifferences", 0), ("concurrency", 16), ("reconciledAccounts", 256))),
        "bounded HTTP load did not verify the complete finite sample")
    require(isinstance(load.get("samples"), list) and load["samples"], "missing load samples")
    require(broker.get("status") == "SETTLED" and type(broker.get("fundDifferences")) is int
            and broker["fundDifferences"] == 0 and broker.get("balancedAssetTransactions") == 2,
            "broker recovery did not preserve balanced settlement")
    tables = database.get("tables")
    require(database.get("identical") is True and isinstance(tables, dict) and tables,
            "database restore is not identical")
    for table, record in tables.items():
        require(re.fullmatch(r"[a-z_][a-z0-9_]*", table) and isinstance(record, dict)
                and type(record.get("rows")) is int and record["rows"] >= 0
                and isinstance(record.get("digest"), str) and re.fullmatch(r"[0-9a-f]{32}", record["digest"]),
                "invalid restored table digest")
    require(all(table in tables and tables[table]["rows"] > 0 for table in ("spot_delivery", "ledger_transaction")),
            "database restore has no settlement or ledger facts")
    require(kafka.get("verified") is True and kafka.get("ownershipRepairVerified") is True
            and all(type(kafka.get(key)) is int and kafka[key] == expected for key, expected in (
                ("originalMessages", 10), ("restoredCommittedOffset", 5), ("finalEndOffset", 11))),
            "Kafka volume recovery/ownership/offset evidence is incomplete")
    return {"httpLoad": True, "brokerRecovery": True, "databaseRestore": True, "kafkaVolumeMigration": True}


def build_bundle(repo, application_dir, test_dir, runtime_dir, web_dir, output):
    require(os.environ.get("GITHUB_REPOSITORY") == REPOSITORY, "unexpected GitHub repository")
    commit = os.environ.get("GITHUB_SHA", "")
    require(re.fullmatch(r"[0-9a-f]{40}", commit) is not None, "missing full GitHub source commit")
    values = [os.environ.get(key, "") for key in ("GITHUB_RUN_ID", "GITHUB_RUN_ATTEMPT")]
    require(all(re.fullmatch(r"[1-9][0-9]*", value) for value in values), "missing GitHub run identity")
    run_id, attempt = map(int, values)
    applications = list(regular_files(application_dir).values())
    require(len(applications) == 1 and applications[0].suffix == ".jar", "expected exactly one CI-verified JAR")
    application = applications[0]
    with zipfile.ZipFile(application) as jar:
        require("BOOT-INF/classes/dev/fincore/FinCoreApplication.class" in jar.namelist(),
                "CI application is not the executable FinCore JAR")
    tests = test_summary(test_dir)
    runtime = runtime_summary(runtime_dir)
    web_files = regular_files(web_dir)
    require("index.html" in web_files and not {"release.json", "deployment.json"}.intersection(web_files),
            "missing homepage or unexpected web release metadata")
    require(any(name.startswith("_next/") and name.endswith(".js") for name in web_files), "missing built frontend scripts")
    require(not output.exists() and not output.is_symlink(), "bundle output already exists; refusing to replace it")
    jar_digest = sha256(application)
    web_assets = {name: sha256(path) for name, path in web_files.items()}
    release = {
        "releaseId": "ci-%d-%s" % (run_id, commit[:7]),
        "backendCommit": commit, "frontendCommit": commit,
        "backendJarSha256": jar_digest, "applicationSha256": jar_digest,
        "webIndexSha256": web_assets["index.html"], "repository": REPOSITORY,
        "provenance": {"workflowPath": ".github/workflows/ci.yml", "runId": run_id,
                       "runAttempt": attempt, "sourceCommit": commit},
        "ciUrl": "https://github.com/%s/actions/runs/%d" % (REPOSITORY, run_id),
        "databaseVersion": "10", "tests": tests, "runtimeEvidence": runtime, "webAssets": web_assets,
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=".fincore-bundle-", dir=str(output.parent)))
    try:
        shutil.copyfile(application, staging / "app.jar")
        for name, path in web_files.items():
            target = staging / "web" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, target)
        dockerfile = repo / "scripts/deploy/Dockerfile.release"
        require(dockerfile.is_file() and not dockerfile.is_symlink(), "missing release Dockerfile")
        shutil.copyfile(dockerfile, staging / "Dockerfile.release")
        (staging / ".dockerignore").write_text("**\n!app.jar\n!Dockerfile.release\n", encoding="utf-8")
        (staging / "release.json").write_text(json.dumps(release, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        files = regular_files(staging)
        sums = "".join("%s  %s\n" % (sha256(path), name) for name, path in files.items())
        (staging / "SHA256SUMS").write_text(sums, encoding="utf-8")
        staging.rename(output)
    finally:
        if staging.exists():
            shutil.rmtree(staging)
    print("Built %s: %d verified Java tests, %d frontend files" % (release["releaseId"], tests["total"], len(web_assets)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("extract-source", "build"))
    parser.add_argument("--repo-dir", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--destination", type=Path)
    parser.add_argument("--application-dir", type=Path)
    parser.add_argument("--test-dir", type=Path)
    parser.add_argument("--runtime-dir", type=Path)
    parser.add_argument("--web-dir", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    repo = args.repo_dir.resolve()
    if args.action == "extract-source":
        extract_source(repo, args.destination or repo.parent / "fincore-demo-site")
    else:
        build_bundle(repo, args.application_dir or repo / "target/ci-input/application",
                     args.test_dir or repo / "target/ci-input/test-evidence",
                     args.runtime_dir or repo / "target/ci-input/runtime-evidence",
                     args.web_dir or repo.parent / "fincore-demo-site/outputs/cloud-web",
                     args.output or repo / "target/release-bundle")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, ET.ParseError, zipfile.BadZipFile) as failure:
        raise SystemExit("Release bundle rejected: " + str(failure))
