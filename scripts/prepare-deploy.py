#!/usr/bin/env python3
"""Create a private Ansible inventory from the deployment job's Secrets."""

import ipaddress
import json
import os
import re
import shlex
import sys
from pathlib import Path


def required(name):
    value = os.environ.get(name, "").strip()
    if not value:
        raise ValueError(f"GitHub Actions Secret {name} is required for deployment")
    return value


def prepare(directory):
    host = required("SSH_HOST")
    user = required("SSH_USER")
    port = os.environ.get("SSH_PORT", "").strip() or "22"
    key = required("SSH_PRIVATE_KEY").replace("\r\n", "\n")
    known_hosts = required("SSH_KNOWN_HOSTS").replace("\r\n", "\n")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:-]*", host):
        raise ValueError("SSH_HOST must be a hostname or IP address")
    if host.lower() in {"localhost", "localhost.localdomain"}:
        raise ValueError("Deployment must target a separate Linux server")
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        address = None
    if address is not None and (address.is_loopback or address.is_unspecified):
        raise ValueError("Deployment must target a separate Linux server")
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_-]*", user):
        raise ValueError("SSH_USER is not a supported Linux account name")
    if not re.fullmatch(r"[0-9]+", port) or not 1 <= int(port) <= 65535:
        raise ValueError("SSH_PORT must be 1..65535")

    directory = Path(directory).resolve()
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    directory.chmod(0o700)
    key_path = directory / "id_deploy"
    hosts_path = directory / "known_hosts"
    for path, content in ((key_path, key), (hosts_path, known_hosts)):
        path.write_text(content + "\n", encoding="utf-8")
        path.chmod(0o600)
    inventory = {"all": {"children": {"shortener": {"hosts": {"app": {
        "ansible_host": host,
        "ansible_user": user,
        "ansible_port": int(port),
        "ansible_ssh_private_key_file": str(key_path),
        "shortener_ssh_known_hosts": str(hosts_path),
        "ansible_python_interpreter": "/usr/bin/python3",
        "ansible_ssh_common_args": "-o StrictHostKeyChecking=yes -o IdentitiesOnly=yes "
                                   "-o UserKnownHostsFile=" + shlex.quote(str(hosts_path)),
    }}}}}}
    inventory_path = directory / "inventory.json"
    inventory_path.write_text(json.dumps(inventory), encoding="utf-8")
    inventory_path.chmod(0o600)
    return inventory_path


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: python3 scripts/prepare-deploy.py PRIVATE_DIRECTORY")
    try:
        prepare(sys.argv[1])
    except (ValueError, OSError) as failure:
        # Do not echo file contents, addresses, usernames or the underlying OS error.
        message = str(failure) if isinstance(failure, ValueError) else "Cannot create private deployment files"
        raise SystemExit(message) from None
    print("Private SSH inventory prepared; host key verification is enabled.")
