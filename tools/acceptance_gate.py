#!/usr/bin/env python3
"""Kaeni acceptance gate (docs/ACCEPTANCE.md).

Runs every automated check that can run in this environment and
writes docs/ACCEPTANCE-REPORT.md. Exit codes:
  0  automated gate passed AND no unproven device items remain
     (only possible with --device-evidence pointing at a real run)
  1  an automated check failed
  2  automated checks passed but device/emulator items are still
     UNPROVEN — the build is a candidate, do not recommend download
"""
import argparse
import datetime
import json
import shutil
import time
import hashlib
import os
import pathlib
import re
import subprocess
import sys
import urllib.request
import zipfile
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
HOME = pathlib.Path.home()
TOOLS = HOME / "workspace/tools/android-build"
MIRROR = TOOLS / "scripts/mirror_loop.py"
SDK = TOOLS / "sdk"
JAVA_HOME = TOOLS / "jdk-17.0.21.1+2"
ANDROID_ALL_VERSION = "15-robolectric-12650502-i7"  # Robolectric 4.14.1, SDK 35
ANDROID_ALL_JAR = f"android-all-instrumented-{ANDROID_ALL_VERSION}.jar"

results = []  # (name, status, detail) status: PASS/FAIL/UNPROVEN


def record(name, status, detail=""):
    results.append((name, status, detail))
    print(f"[{status}] {name} {detail}", flush=True)


def run(cmd, timeout=1800):
    print("+", " ".join(str(c) for c in cmd), flush=True)
    proc = subprocess.run(
        [str(c) for c in cmd], cwd=ROOT, capture_output=True,
        text=True, timeout=timeout,
    )
    tail = "\n".join((proc.stdout + proc.stderr).strip().splitlines()[-15:])
    print(tail, flush=True)
    return proc.returncode, proc.stdout + proc.stderr


def provision_android_all():
    dest_dir = ROOT / ".robolectric-deps"
    dest_dir.mkdir(exist_ok=True)
    dest = dest_dir / ANDROID_ALL_JAR
    if dest.exists() and dest.stat().st_size > 10_000_000:
        try:
            with zipfile.ZipFile(dest) as zf:
                if zf.testzip() is None:
                    record("android-all provisioned", "PASS",
                           f"{dest.stat().st_size} bytes (cached)")
                    return True
        except Exception:
            pass
    url = ("https://repo.maven.apache.org/maven2/org/robolectric/"
           f"android-all-instrumented/{ANDROID_ALL_VERSION}/{ANDROID_ALL_JAR}")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler())
    try:
        with opener.open(url, timeout=120) as response:
            data = response.read()
        dest.write_bytes(data)
        with zipfile.ZipFile(dest) as zf:
            assert zf.testzip() is None
        record("android-all provisioned", "PASS", f"{len(data)} bytes")
        return True
    except Exception as exc:  # noqa: BLE001 - report, do not hide
        record("android-all provisioned", "FAIL", repr(exc))
        return False


def gradle_tasks(tasks, label):
    code, output = run([sys.executable, MIRROR] + tasks)
    detail = f"exit={code}"
    match = re.search(r"OK \(([0-9]+) tests?\)", output)
    if match:
        detail += f" junit_ok_tests={match.group(1)}"
    record(label, "PASS" if code == 0 else "FAIL", detail)
    return code == 0


def count_unit_tests(since_epoch=None):
    total = failures = errors = skipped = 0
    reports = list((ROOT / "app/build/test-results").rglob("TEST-*.xml"))
    if since_epoch is not None:
        reports = [r for r in reports if r.stat().st_mtime >= since_epoch]
    for report in reports:
        try:
            root = ET.parse(report).getroot()
        except ET.ParseError:
            continue
        total += int(root.get("tests", 0))
        failures += int(root.get("failures", 0))
        errors += int(root.get("errors", 0))
        skipped += int(root.get("skipped", 0))
    return total, failures, errors, skipped


def inspect_apk(path, expected_abis, label):
    if not path.exists():
        record(label, "FAIL", f"missing {path}")
        return False
    env = dict(os.environ)
    env["JAVA_HOME"] = str(JAVA_HOME)
    env["PATH"] = f"{JAVA_HOME}/bin:" + env.get("PATH", "")
    aapt2 = SDK / "build-tools/35.0.0/aapt2"
    badging = subprocess.run(
        [str(aapt2), "dump", "badging", str(path)],
        capture_output=True, text=True, env=env,
    ).stdout
    package_ok = "name='com.kaeni.assistant'" in badging
    version = re.search(r"versionName='([^']+)'", badging)
    version_code = re.search(r"versionCode='([0-9]+)'", badging)
    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    expected_name = re.search(r'versionName = "([^"]+)"', gradle).group(1)
    expected_code = re.search(r"versionCode = ([0-9]+)", gradle).group(1)
    expected_full_name = expected_name + ("-emulator" if "emulator" in label else "")
    version_ok = bool(version and version.group(1) == expected_full_name
                      and version_code and version_code.group(1) == expected_code)
    permissions = subprocess.run(
        [str(aapt2), "dump", "permissions", str(path)],
        capture_output=True, text=True, env=env,
    ).stdout
    xmltree = subprocess.run(
        [str(aapt2), "dump", "xmltree", str(path), "--file", "AndroidManifest.xml"],
        capture_output=True, text=True, env=env,
    ).stdout
    manifest_ok = all(token in xmltree for token in [
        "com.sdu.didi.psnger", "com.whatsapp", "com.ubercab",
        "android.permission.RECORD_AUDIO",
    ]) and "com.microsoft" not in xmltree.lower()
    with zipfile.ZipFile(path) as zf:
        dex_bytes = b"".join(
            zf.read(name) for name in zf.namelist()
            if re.fullmatch(r"classes[0-9]*\.dex", name)
        )
    forbidden_ok = b"speech.platform.bing.com" not in dex_bytes and \
        b"MicrosoftEdge" not in dex_bytes
    with zipfile.ZipFile(path) as zf:
        libs = sorted({n.split("/")[1] for n in zf.namelist()
                       if n.startswith("lib/") and n.endswith(".so")})
    abis_ok = libs == sorted(expected_abis)
    signer = subprocess.run(
        [str(SDK / "build-tools/35.0.0/apksigner"), "verify",
         "--print-certs", str(path)],
        capture_output=True, text=True, env=env,
    )
    cert = re.search(r"SHA-256 digest: ([0-9a-fA-F]+)", signer.stdout)
    sha = hashlib.sha256(path.read_bytes()).hexdigest()
    ok = (package_ok and version_ok and abis_ok and manifest_ok
          and forbidden_ok and signer.returncode == 0 and cert is not None)
    record(
        label, "PASS" if ok else "FAIL",
        f"version={version.group(1) if version else '?'} "
        f"code={version_code.group(1) if version_code else '?'} "
        f"abis={libs} size={path.stat().st_size} sha256={sha} "
        f"signer_sha256={cert.group(1).lower() if cert else '?'} "
        f"manifest_ok={manifest_ok} forbidden_cloud_tts_absent={forbidden_ok}",
    )
    return ok


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--device-evidence",
        help="path to a real emulator/device acceptance run log; "
             "without it device items stay UNPROVEN",
    )
    args = parser.parse_args()
    gate_started = time.time()
    # Stale outputs must never count: remove prior unit reports.
    shutil.rmtree(ROOT / "app/build/test-results", ignore_errors=True)
    record("gate started", "PASS",
           datetime.datetime.now(datetime.timezone.utc).isoformat())

    ok = provision_android_all()
    if True:
        ok = gradle_tasks(
            [":app:assemblePhoneDebug", ":app:assembleEmulatorDebug"],
            "assemble phone+emulator debug",
        ) and ok
        ok = gradle_tasks([":app:lintPhoneDebug"], "lint phone debug") and ok
        ok = gradle_tasks(
            [":app:acceptanceUnitTests"],
            "unit + Robolectric + Compose tests",
        ) and ok
        ok = gradle_tasks(
            [":app:assembleEmulatorDebugAndroidTest",
             ":app:assemblePhoneDebugAndroidTest"],
            "instrumentation tests compile",
        ) and ok

    total, failures, errors, skipped = count_unit_tests(since_epoch=gate_started - 5)
    # acceptanceUnitTests reports through JUnitCore stdout (recorded
    # above); XML reports are counted when the standard Gradle test
    # task produced them. Either way a failed task already failed
    # the gate, and zero executed tests is a failure.
    junit_ok = any("junit_ok_tests=" in detail for _, _, detail in results)
    if not junit_ok:
        # JUnitCore verdict persisted by the acceptanceUnitTests task.
        verdict = ROOT / "app/build/acceptance-unit-tests.txt"
        if verdict.exists() and re.search(
            r"OK \([0-9]+ tests?\)", verdict.read_text(errors="replace")
        ):
            junit_ok = True
    report_ok = (total > 0 and not failures and not errors) or junit_ok
    record(
        "unit test report", "PASS" if report_ok else "FAIL",
        f"xml_tests={total} failures={failures} errors={errors} "
        f"skipped={skipped} junitcore_ok={junit_ok}",
    )
    ok = ok and report_ok

    phone_apk = ROOT / "app/build/outputs/apk/phone/debug/app-phone-debug.apk"
    emu_apk = ROOT / "app/build/outputs/apk/emulator/debug/app-emulator-debug.apk"
    ok = inspect_apk(phone_apk, ["arm64-v8a", "armeabi-v7a"],
                     "phone APK inspection") and ok
    ok = inspect_apk(emu_apk, ["x86_64"], "emulator APK inspection") and ok

    device_items = [
        "A1 upgrade data preservation on the user's phone",
        "A6 wake over secure lock with his voice",
        "A7/A8 wake/no-self-open while using the unlocked phone",
        "A9 microphone + Midad/Google fallback with real audio",
        "A10/A11 offline/provider brains at runtime",
        "A12 Egyptian pronunciation by ear",
        "A13 audible no-cut-off speech",
        "A14 DiDi opens on his phone",
        "A15 exact reminder timing (MIUI)",
        "A18 accessibility in real apps",
        "A19 battery/memory soak on his phone",
        "A20 lock/rotation/permission lifecycle on his phone",
    ]
    evidence_ok = False
    evidence_detail = "no emulator/device run evidence"
    if args.device_evidence:
        try:
            evidence = json.loads(
                pathlib.Path(args.device_evidence).read_text(encoding="utf-8")
            )
            phone_sha = hashlib.sha256(phone_apk.read_bytes()).hexdigest()
            items = evidence.get("items", {})
            evidence_ok = (
                evidence.get("apk_sha256") == phone_sha
                and bool(evidence.get("device"))
                and bool(evidence.get("run_at"))
                and all(items.get(item) == "PASS" for item in device_items)
            )
            evidence_detail = (
                f"device={evidence.get('device')} run_at={evidence.get('run_at')} "
                f"apk_sha256_match={evidence.get('apk_sha256') == phone_sha} "
                f"items_pass={sum(1 for i in device_items if items.get(i) == 'PASS')}"
                f"/{len(device_items)}"
            )
        except Exception as exc:  # noqa: BLE001
            evidence_detail = f"invalid device evidence: {exc!r}"
    if evidence_ok:
        record("device/emulator evidence", "PASS", evidence_detail)
        for item in device_items:
            record(item, "PASS", evidence_detail)
    else:
        for item in device_items:
            record(item, "UNPROVEN", evidence_detail)

    report = ROOT / "docs/ACCEPTANCE-REPORT.md"
    lines = [
        "# Kaeni acceptance report",
        "",
        "Generated by `tools/acceptance_gate.py`. See `docs/ACCEPTANCE.md`.",
        "",
        "| Check | Status | Detail |",
        "|---|---|---|",
    ]
    for name, status, detail in results:
        lines.append(f"| {name} | {status} | {detail} |")
    unproven = [n for n, s, _ in results if s == "UNPROVEN"]
    failed = [n for n, s, _ in results if s == "FAIL"]
    lines += ["", "## Verdict", ""]
    if failed:
        lines.append(f"REJECTED — automated failures: {', '.join(failed)}")
    elif unproven:
        lines.append(
            "CANDIDATE ONLY — automated gate passed, but "
            f"{len(unproven)} device/emulator items are UNPROVEN. "
            "Do not recommend downloading; do not call it 100% tested."
        )
    else:
        lines.append("ACCEPTED — every item proven at its minimum evidence level.")
    report.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"report: {report}", flush=True)

    if failed or not ok:
        return 1
    if unproven:
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
