#!/usr/bin/env python3
"""Exercise the mapped container port without following external redirects."""

import http.client
import json
import sys
import time
import urllib.parse
from pathlib import Path


def request(endpoint, method, path, body=None, headers=None):
    address = urllib.parse.urlsplit(endpoint)
    connection = http.client.HTTPConnection(address.hostname, address.port, timeout=3)
    try:
        connection.request(method, path, body=body, headers=headers or {})
        response = connection.getresponse()
        headers = {name.lower(): value for name, value in response.getheaders()}
        return response.status, headers, response.read()
    finally:
        connection.close()


def wait_for_health(endpoint):
    deadline = time.monotonic() + 30
    while True:
        try:
            status, _, body = request(endpoint, "GET", "/health")
            if status == 200 and json.loads(body) == {"status": "ok"}:
                return
        except (OSError, http.client.HTTPException, ValueError):
            pass
        if time.monotonic() >= deadline:
            raise RuntimeError("HTTP /health did not become ready within 30 seconds")
        time.sleep(0.2)


def expect_redirect(endpoint, code, target):
    status, headers, _ = request(endpoint, "GET", "/" + code)
    assert status == 302, f"Expected redirect, got {status}"
    assert headers.get("location") == target, headers


def prepare(endpoint, state_path):
    wait_for_health(endpoint)
    target = "https://example.com/docker-smoke"
    form = urllib.parse.urlencode({"url": target, "limit": 2}).encode("utf-8")
    status, headers, body = request(
        endpoint,
        "POST",
        "/api/links",
        form,
        {"Content-Type": "application/x-www-form-urlencoded; charset=UTF-8"},
    )
    assert status == 201, f"Expected creation, got {status}: {body!r}"
    link = json.loads(body)
    assert set(link) == {
        "code", "shortUrl", "ownerId", "target", "limit", "visits", "expiresAt"
    }, link
    assert link["shortUrl"] == "http://localhost:8080/" + link["code"], link
    assert headers.get("location") == link["shortUrl"], headers
    assert link["target"] == target and link["limit"] == 2 and link["visits"] == 0, link
    expect_redirect(endpoint, link["code"], target)
    state_path.write_text(json.dumps(link), encoding="utf-8")


def verify(endpoint, state_path):
    wait_for_health(endpoint)
    link = json.loads(state_path.read_text(encoding="utf-8"))
    expect_redirect(endpoint, link["code"], link["target"])
    status, headers, body = request(endpoint, "GET", "/" + link["code"])
    assert status == 410, f"Expected exhausted link, got {status}: {body!r}"
    assert "error" in json.loads(body), body
    assert headers.get("cache-control") == "no-store", headers


if __name__ == "__main__":
    if len(sys.argv) != 4 or sys.argv[1] not in {"prepare", "verify"}:
        raise SystemExit("Usage: python3 http-e2e.py prepare|verify ENDPOINT STATE_FILE")
    phase, endpoint, state_file = sys.argv[1:]
    {"prepare": prepare, "verify": verify}[phase](endpoint, Path(state_file))
