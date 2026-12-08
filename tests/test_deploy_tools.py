import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]


def load(name):
    spec = importlib.util.spec_from_file_location(name, ROOT / "scripts" / (name.replace("_", "-") + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


prepare = load("prepare_deploy")
deploy = load("run_deploy")


class DeploymentToolsTest(unittest.TestCase):
    def environment(self):
        return {"SSH_HOST": "deploy.example.test", "SSH_USER": "student", "SSH_PORT": "2222",
                "SSH_PRIVATE_KEY": "synthetic-key-for-unit-test", "SSH_KNOWN_HOSTS": "synthetic-known-host"}

    def test_inventory_preserves_strict_host_checking_without_logging_credentials(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, self.environment(), clear=True):
            path = prepare.prepare(directory)
            host = json.loads(path.read_text(encoding="utf-8"))["all"]["children"]["shortener"]["hosts"]["app"]
            self.assertEqual("deploy.example.test", host["ansible_host"])
            self.assertEqual(2222, host["ansible_port"])
            self.assertIn("StrictHostKeyChecking=yes", host["ansible_ssh_common_args"])
            self.assertIn("IdentitiesOnly=yes", host["ansible_ssh_common_args"])

    def test_inventory_rejects_local_runner_and_ssh_option_injection(self):
        for field, value in (("SSH_HOST", "127.0.0.1"), ("SSH_HOST", "::1"), ("SSH_HOST", "localhost"),
                             ("SSH_HOST", "server -oProxyCommand=bad"), ("SSH_USER", "user; command"),
                             ("SSH_PORT", "0"), ("SSH_PORT", "65536")):
            with self.subTest(field=field, value=value), tempfile.TemporaryDirectory() as directory:
                environment = self.environment()
                environment[field] = value
                with patch.dict(os.environ, environment, clear=True), self.assertRaises(ValueError):
                    prepare.prepare(directory)

    def test_missing_secret_fails_before_creating_inventory(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True):
            with self.assertRaisesRegex(ValueError, "SSH_HOST"):
                prepare.prepare(directory)
            self.assertFalse((Path(directory) / "inventory.json").exists())

    def test_redacts_all_configured_credentials(self):
        environment = self.environment()
        environment["SSH_PRIVATE_KEY"] = "synthetic-first-line\nsynthetic-second-line"
        output = " ".join(environment.values()) + " synthetic-second-line"
        redacted = deploy.redact(output, environment)
        for value in environment.values():
            self.assertNotIn(value, redacted)
        self.assertNotIn("synthetic-second-line", redacted)

    def test_recap_reads_last_result_and_preserves_changed_count(self):
        output = "app : ok=1 changed=9 unreachable=0 failed=0\nPLAY RECAP ***\napp : ok=5 changed=0 unreachable=0 failed=0 skipped=0 rescued=0 ignored=0\n"
        self.assertEqual({"ok": 5, "changed": 0, "unreachable": 0, "failed": 0}, deploy.recap(output))

    def test_recap_rejects_failure_missing_and_multiple_hosts(self):
        for output in ("", "PLAY RECAP\napp : ok=1 changed=0 unreachable=1 failed=0\n",
                       "PLAY RECAP\napp : ok=1 changed=0 unreachable=0 failed=1\n",
                       "PLAY RECAP\napp : ok=0 changed=0 unreachable=0 failed=0\n",
                       "PLAY RECAP\napp : ok=1 changed=0 unreachable=0 failed=0\nother : ok=1 changed=0 unreachable=0 failed=0\n"):
            with self.subTest(output=output), self.assertRaises(ValueError):
                deploy.recap(output)

    def test_repeat_changes_block_http_acceptance(self):
        changed = {"ok": 2, "changed": 1, "unreachable": 0, "failed": 0}
        with tempfile.TemporaryDirectory() as directory, patch.object(deploy, "run_playbook", return_value=changed) as playbook:
            with self.assertRaisesRegex(RuntimeError, "idempotence"):
                deploy.run("unused-inventory.json", directory)
            self.assertEqual(2, playbook.call_count)
            summary = json.loads((Path(directory) / "summary.json").read_text(encoding="utf-8"))
            self.assertEqual("not-complete", summary["status"])


if __name__ == "__main__":
    unittest.main()
