#!/usr/bin/env python3
"""Forced SSH command: deploy one pinned shortener image, or verify staging.

Install this file outside a checkout, owned by the operator and unwritable by
the SSH caller. Use an authorized_keys forced command with restrict; this file
deliberately accepts no command-line options and never executes a shell.
"""

import fcntl
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import urllib.parse


NAME = "java-url-shortener-staging"
VOLUME = NAME + "-data"
NETWORK = NAME
LABEL = "io.github.nikndip.shortener.staging"
IMAGE_PATTERN = r"ghcr\.io/nikndip/java-url-shortener-ci@sha256:[0-9a-f]{64}"
HOME = "/home/devtracker"
BASE_URL = "http://localhost:18081/"
JAVA_OPTIONS = "-Xms32m -Xmx256m"
BRIDGE_OPTIONS = {"com.docker.network.enable_ipv4": "true", "com.docker.network.enable_ipv6": "false"}
ENTRYPOINT = ["java", "-Dfile.encoding=UTF-8", "-Djava.awt.headless=true",
              "-jar", "/app/java-url-shortener.jar"]
COMMAND = ["--http", "--bind", "0.0.0.0", "--port", "8080",
           "--base-url", BASE_URL]
ENVIRONMENT = {"PATH": "/usr/bin:/bin", "HOME": HOME, "LANG": "C.UTF-8"}


def docker(*args, missing_error=None, timeout=60):
    result = subprocess.run(
        ["/usr/bin/docker", *args], env=ENVIRONMENT, stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        timeout=timeout, check=False,
    )
    if result.returncode:
        # Inspect failures must not be interpreted as absence when Docker itself
        # is unavailable. The daemon's explicit missing-object error is required.
        if missing_error and result.stderr.strip().endswith(missing_error):
            return None
        raise RuntimeError("Docker operation failed: " + args[0])
    return result.stdout


def inspect(kind, name):
    missing_errors = {
        "container": f"No such container: {name}",
        "volume": f"get {name}: no such volume",
        "network": f"network {name} not found",
    }
    value = docker(kind, "inspect", name, missing_error=missing_errors[kind])
    return json.loads(value)[0] if value is not None else None


def own(value, kind):
    if value is None:
        return
    labels = value.get("Config", {}).get("Labels") if kind == "container" else value.get("Labels")
    if (labels or {}).get(LABEL) != "true":
        raise RuntimeError("Refusing conflicting unowned " + kind)


def resources():
    container = inspect("container", NAME)
    volume = inspect("volume", VOLUME)
    network = inspect("network", NETWORK)
    for kind, value in (("container", container), ("volume", volume), ("network", network)):
        own(value, kind)
    if volume and (volume.get("Driver") != "local" or volume.get("Options")):
        raise RuntimeError("Unexpected staging volume configuration")
    if network:
        options = network.get("Options") or {}
        if (network.get("Driver") != "bridge" or network.get("Internal") or network.get("EnableIPv6")
                or any(BRIDGE_OPTIONS.get(key) != value for key, value in options.items())):
            raise RuntimeError("Unexpected staging network configuration")
    return container, volume, network


def expected(container, image):
    config = container.get("Config", {})
    host = container.get("HostConfig", {})
    mounts = container.get("Mounts", [])
    return (
        config.get("Image") == image
        and config.get("Entrypoint") == [ENTRYPOINT[0]]
        and config.get("Cmd") == ENTRYPOINT[1:] + COMMAND
        and config.get("User") == "10001:10001"
        and "JAVA_TOOL_OPTIONS=" + JAVA_OPTIONS in config.get("Env", [])
        and host.get("Memory") == 512 * 1024 * 1024
        and host.get("MemorySwap") == 512 * 1024 * 1024
        and host.get("NanoCpus") == 500000000
        and host.get("RestartPolicy") == {"Name": "unless-stopped", "MaximumRetryCount": 0}
        and host.get("NetworkMode") == NETWORK
        and set(container.get("NetworkSettings", {}).get("Networks", {})) == {NETWORK}
        and host.get("PortBindings") == {"8080/tcp": [{"HostIp": "127.0.0.1", "HostPort": "18081"}]}
        and not host.get("PublishAllPorts")
        and not host.get("Privileged")
        and not host.get("Devices")
        and not host.get("DeviceRequests")
        and not host.get("VolumesFrom")
        and not host.get("PidMode")
        and not host.get("IpcMode") == "host"
        and host.get("CapDrop") == ["ALL"]
        and not host.get("CapAdd")
        and "no-new-privileges" in host.get("SecurityOpt", [])
        and len(mounts) == 1
        and mounts[0].get("Type") == "volume"
        and mounts[0].get("Name") == VOLUME
        and mounts[0].get("Destination") == "/app/data"
        and mounts[0].get("RW") is True
    )


def request(method, path, body=None, headers=None):
    # http.client neither follows redirects nor consults HTTP(S)_PROXY.
    connection = http.client.HTTPConnection("127.0.0.1", 18081, timeout=3)
    try:
        connection.request(method, path, body, headers or {})
        response = connection.getresponse()
        result = response.status, {key.lower(): value for key, value in response.getheaders()}, response.read(65537)
        if len(result[2]) > 65536:
            raise RuntimeError("Unexpected HTTP response size")
        return result
    finally:
        connection.close()


def health():
    deadline = time.monotonic() + 40
    while True:
        try:
            status, _, body = request("GET", "/health")
            if status == 200 and json.loads(body) == {"status": "ok"}:
                return
        except (OSError, http.client.HTTPException, ValueError):
            pass
        if time.monotonic() >= deadline:
            raise RuntimeError("Staging health check timed out")
        time.sleep(0.5)


def deploy(image):
    container, volume, network = resources()
    if (container and volume and network and expected(container, image)
            and container.get("State", {}).get("Running")):
        # A repeat deployment does not pull, restart, or change application data.
        health()
        print("changed=0")
        return
    docker("pull", image, timeout=300)
    # Check ownership again before any destructive operation.
    container, volume, network = resources()
    if volume is None:
        docker("volume", "create", "--label", LABEL + "=true", VOLUME)
    if network is None:
        docker("network", "create", "--driver", "bridge", "--label", LABEL + "=true", NETWORK)
    if container is not None:
        docker("container", "rm", "--force", NAME)
    docker(
        "run", "--detach", "--name", NAME, "--label", LABEL + "=true",
        "--network", NETWORK, "--publish", "127.0.0.1:18081:8080",
        "--mount", "type=volume,source=" + VOLUME + ",target=/app/data",
        "--user", "10001:10001", "--memory", "512m", "--memory-swap", "512m",
        "--cpus", "0.5", "--restart", "unless-stopped", "--cap-drop", "ALL",
        "--security-opt", "no-new-privileges",
        "--env", "JAVA_TOOL_OPTIONS=" + JAVA_OPTIONS,
        "--entrypoint", ENTRYPOINT[0], image, *ENTRYPOINT[1:], *COMMAND,
    )
    current = inspect("container", NAME)
    own(current, "container")
    # Docker represents --entrypoint java plus subsequent arguments as a
    # single-item Entrypoint and a combined Cmd, rather than Dockerfile arrays.
    if not expected(current, image):
        raise RuntimeError("Unexpected staging container configuration")
    health()
    print("changed=1")


def verify():
    container, volume, network = resources()
    if (not container or not volume or not network
            or not re.fullmatch(IMAGE_PATTERN, container.get("Config", {}).get("Image", ""))
            or not expected(container, container["Config"]["Image"])
            or not container.get("State", {}).get("Running")):
        raise RuntimeError("Staging container is not running with the expected configuration")
    health()
    target = "https://example.com/ci-deploy-check"
    body = urllib.parse.urlencode({"url": target, "limit": 2}).encode("ascii")
    status, headers, body = request("POST", "/api/links", body, {
        "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
    })
    if status != 201:
        raise RuntimeError("Staging link creation failed")
    link = json.loads(body)
    code = link.get("code", "")
    if (not isinstance(code, str) or not re.fullmatch(r"[A-Za-z0-9]{4,32}", code)
            or link.get("shortUrl") != BASE_URL + code
            or headers.get("location") != BASE_URL + code
            or link.get("target") != target or link.get("limit") != 2
            or link.get("visits") != 0):
        raise RuntimeError("Unexpected staging link response")
    for _ in range(2):
        status, headers, _ = request("GET", "/" + code)
        if status != 302 or headers.get("location") != target:
            raise RuntimeError("Staging redirect check failed")
    status, _, _ = request("GET", "/" + code)
    if status != 410:
        raise RuntimeError("Staging visit limit check failed")
    print("201 302 302 410")


def main():
    command = os.environ.get("SSH_ORIGINAL_COMMAND", "")
    match = re.fullmatch("deploy (" + IMAGE_PATTERN + ")", command)
    if len(sys.argv) != 1 or (command != "verify" and match is None):
        raise RuntimeError("Only verify or deploy with the approved image digest is allowed")
    lock_dir = Path(HOME) / ".local/state/shortener-ci"
    lock_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (lock_dir / "deploy.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if match:
            deploy(match.group(1))
        else:
            verify()


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, ValueError, KeyError, TypeError,
            subprocess.TimeoutExpired, http.client.HTTPException) as error:
        # Never relay registry output, application bodies, or environment values.
        message = str(error) if isinstance(error, RuntimeError) else "Staging operation failed"
        print(message, file=sys.stderr)
        sys.exit(1)
