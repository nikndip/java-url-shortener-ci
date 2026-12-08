#!/usr/bin/env python3
"""Run deployment twice, check idempotence, and save redacted evidence."""

import json
import os
import re
import subprocess
import sys
from pathlib import Path

SECRET_NAMES = ("SSH_HOST", "SSH_USER", "SSH_PORT", "SSH_PRIVATE_KEY", "SSH_KNOWN_HOSTS")


def redact(text, environment):
    values = set()
    for name in SECRET_NAMES:
        value = environment.get(name, "").strip()
        if value:
            values.add(value)
            values.add(value.replace("\r\n", "\n"))
            if name in {"SSH_PRIVATE_KEY", "SSH_KNOWN_HOSTS"}:
                values.update(line.strip() for line in value.splitlines() if line.strip())
    for value in sorted(values, key=len, reverse=True):
        text = text.replace(value, "[redacted]")
    return text


def recap(text):
    if "PLAY RECAP" not in text:
        raise ValueError("Ansible did not produce a final play recap")
    tail = text.rsplit("PLAY RECAP", 1)[1]
    rows = re.findall(r"(?m)^([\w.-]+)\s*:\s*ok=(\d+)\s+changed=(\d+)\s+unreachable=(\d+)\s+failed=(\d+)", tail)
    if len(rows) != 1 or rows[0][0] != "app":
        raise ValueError("Expected exactly one managed host in the play recap")
    _, ok, changed, unreachable, failed = rows[0]
    stats = dict(zip(("ok", "changed", "unreachable", "failed"), map(int, (ok, changed, unreachable, failed))))
    if stats["ok"] == 0 or stats["unreachable"] or stats["failed"]:
        raise ValueError("Managed-host verification failed")
    return stats


def run_playbook(playbook, inventory, report, environment):
    command = ["ansible-playbook", "-i", str(inventory), playbook]
    result = subprocess.run(command, env=environment, capture_output=True, text=True, encoding="utf-8", check=False)
    output = result.stdout + result.stderr
    report.write_text(redact(output, environment), encoding="utf-8")
    if result.returncode:
        raise RuntimeError(f"{playbook} failed; see its redacted evidence log")
    return recap(output)


def run(inventory, reports):
    inventory, reports = Path(inventory), Path(reports)
    reports.mkdir(parents=True, exist_ok=True)
    environment = dict(os.environ, ANSIBLE_NOCOLOR="true", ANSIBLE_FORCE_COLOR="false",
                       ANSIBLE_HOST_KEY_CHECKING="True", ANSIBLE_STDOUT_CALLBACK="default")
    access = environment.get("DEPLOY_ACCESS", "standard")
    if access not in {"standard", "restricted"}:
        raise ValueError("Unsupported deployment access mode")
    suffix = "-shared" if access == "restricted" else ""
    deploy_playbook = f"ansible/deploy{suffix}.yml"
    verify_playbook = f"ansible/verify{suffix}.yml"
    summary = {"status": "not-complete", "image": environment.get("SHORTENER_IMAGE", "")}
    try:
        summary["first"] = run_playbook(deploy_playbook, inventory, reports / "deploy-first.log", environment)
        summary["repeat"] = run_playbook(deploy_playbook, inventory, reports / "deploy-repeat.log", environment)
        if summary["repeat"]["changed"] != 0:
            raise RuntimeError("Repeated deployment changed resources; idempotence is not confirmed")
        summary["http"] = run_playbook(verify_playbook, inventory, reports / "post-deploy-e2e.log", environment)
        summary["http_scenario"] = "POST 201 -> GET 302 -> GET 302 -> GET 410"
        summary["status"] = "passed"
    finally:
        (reports / "summary.json").write_text(redact(json.dumps(summary, indent=2), environment), encoding="utf-8")
    print("Deployment, repeat run (changed=0), and remote HTTP E2E: PASS")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("Usage: python3 scripts/run-deploy.py PRIVATE_INVENTORY EVIDENCE_DIRECTORY")
    try:
        run(sys.argv[1], sys.argv[2])
    except (ValueError, RuntimeError, OSError):
        raise SystemExit("Deployment verification failed; see redacted deployment artifacts.") from None
