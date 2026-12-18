#!/usr/bin/env python3
"""One host-side availability sample. Print only bounded, non-sensitive evidence."""

import concurrent.futures
import datetime
from html.parser import HTMLParser
import json
import os
import re
import subprocess
import sys
import time


class LoginParser(HTMLParser):
    expected = {"title": "Sign in · KibetiPay", "h1": "Sign in to your wallet"}
    overlapping_tag = re.compile(r"<[^<>]*<")

    def __init__(self):
        super().__init__()
        self.found = set()
        self.current = None
        self.text = []

    def parse_starttag(self, i):
        # HTMLParser can otherwise rescan incomplete tags as attributes of earlier tags.
        if self.overlapping_tag.match(self.rawdata, i):
            raise ValueError("Overlapping tags")
        return super().parse_starttag(i)

    def handle_starttag(self, tag, attrs):
        self.current = tag if tag in self.expected else None
        self.text = []

    def handle_data(self, data):
        if self.current:
            self.text.append(data)

    def handle_endtag(self, tag):
        if tag == self.current and "".join(self.text) == self.expected[tag]:
            self.found.add(tag)
        self.current = None


def login(media, body):
    if media != b"text/html":
        return False
    parser = LoginParser()
    try:
        parser.feed(body.decode("utf-8"))
        parser.close()
    except (ValueError, AssertionError):
        return False
    return parser.found == parser.expected.keys()


def ready(media, body):
    if media not in (b"application/json", b"application/vnd.spring-boot.actuator.v3+json"):
        return False
    try:
        health = json.loads(body.decode("utf-8"))
    except (ValueError, RecursionError):
        return False
    return isinstance(health, dict) and health.get("status") == "UP"


def check(deadline, client, url, accept, validate):
    # Disable curlrc, proxies and redirects; the URL must identify the responding surface.
    command = client + [
        "--disable", "--silent", "--noproxy", "*", "--max-time", "5",
        "--max-filesize", "1048576", "--header", f"Accept: {accept}",
        "--write-out", "\n%{http_code}\n%{content_type}", url,
    ]
    try:
        result = subprocess.run(
            command, timeout=deadline - time.monotonic(), stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        )
    except subprocess.TimeoutExpired:
        return "timeout"
    except OSError:
        return "client-unavailable"
    if result.returncode == 28 or time.monotonic() > deadline:
        return "timeout"
    if result.returncode:
        return f"client-exit-{result.returncode}"
    parts = result.stdout.rsplit(b"\n", 2)
    if len(parts) != 3 or not re.fullmatch(rb"[0-9]{3}", parts[1]):
        return "invalid-response"
    body, code, content_type = parts
    if code != b"200":
        return f"http-{code.decode()}"
    media = content_type.split(b";", 1)[0].strip().lower()
    return "ok" if validate(media, body) else "bad-content"


def main():
    timestamp = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
    start = time.monotonic()
    deadline = start + 5
    port = os.getenv("WEB_PORT") or "3080"
    project = os.getenv("COMPOSE_PROJECT_NAME") or "kibetipay-deploy"
    api_client = [
        "docker", "run", "--rm", "--pull=never", "--read-only", "--cap-drop=ALL",
        "--security-opt=no-new-privileges", "--log-driver=none", "--network", f"{project}_default",
        "curlimages/curl:8.20.0",
    ]
    with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
        api = None
        if re.fullmatch("[a-z0-9][a-z0-9_-]*", project):
            api = pool.submit(
                check, deadline, api_client, "http://api:8081/actuator/health/readiness", "application/json", ready
            )
        web = "invalid-port"
        if re.fullmatch("[0-9]{1,5}", port) and 1 <= int(port) <= 65535:
            web = check(deadline, ["curl"], f"http://127.0.0.1:{port}/login", "text/html", login)
        readiness = api.result() if api else "invalid-project"
    finished = time.monotonic()
    ok = web == readiness == "ok" and finished <= deadline
    elapsed_ms = round((finished - start) * 1000)
    print(json.dumps(dict(time=timestamp, web=web, api=readiness, elapsed_ms=elapsed_ms, ok=ok)))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
