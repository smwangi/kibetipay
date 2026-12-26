"""Exercise the host probe against disposable HTTP fixtures, never the deployment."""

import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import time
import unittest
import uuid


PROBE = Path(__file__).resolve().parents[2] / "deploy" / "uptime.py"
FIXTURE = r"""
const http = require('node:http');
function serve(port, path, mode, type, body) {
  return http.createServer((req, res) => {
    if (req.method !== 'GET' || req.url !== path) return res.writeHead(404).end();
    if (mode === 'stall') return;
    if (mode === 'close') return req.socket.destroy();
    if (mode === 'redirect') return res.writeHead(302, {Location: path}).end(body);
    if (mode === 'wrong-type') type = 'text/plain';
    if (mode === 'wrong-page') body = '<title>Sign in · KibetiPay</title>fixture-private';
    if (mode === 'down') body = '{"status":"DOWN","nested":{"status":"UP"}}';
    if (mode === 'broken') body = '{"status":"UP"}fixture-private';
    res.writeHead(mode === 'error' ? 503 : 200, {'Content-Type': type}).end(body);
  }).listen(port);
}
serve(8081, '/actuator/health/readiness', process.argv[2],
      'application/vnd.spring-boot.actuator.v3+json', '{"status": "UP"}');
serve(3000, '/login', process.argv[1], 'text/html; charset=utf-8',
      '<title>Sign in · KibetiPay</title><h1 class="title">Sign in to your wallet</h1>')
  .on('listening', () => console.log('ready'));
"""


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=60).strip()


class LoginTest(unittest.TestCase):
    def test_login_elements(self):
        login = runpy.run_path(PROBE)["login"]
        markers = '<title>Sign in · KibetiPay</title><h1 class="title">Sign in to your wallet</h1>'.encode()
        outage = b"<title>Unavailable</title><h1>Offline</h1>"
        self.assertTrue(login(b"text/html", markers))
        self.assertFalse(login(b"text/html", outage + b"<!--" + markers + b"-->"))
        self.assertFalse(login(b"text/html", outage + b"<script>" + markers + b"</script>"))

    def test_incomplete_heading_tags(self):
        login = runpy.run_path(PROBE)["login"]
        body = "<title>Sign in · KibetiPay</title>".encode() + b"<h1 " * 250_000
        start = time.monotonic()
        self.assertFalse(login(b"text/html", body))
        self.assertLess(time.monotonic() - start, 5)


class UptimeTest(unittest.TestCase):
    def setUp(self):
        self.project = "uptime-" + uuid.uuid4().hex
        self.network = self.project + "_default"
        docker("network", "create", self.network)
        self.addCleanup(self.remove_network)

    def remove_network(self):
        # A timed-out Docker CLI can exit just before curl's own timeout and --rm.
        for _ in range(50):
            if docker("network", "inspect", "--format", "{{len .Containers}}", self.network) == "0":
                break
            time.sleep(0.1)
        docker("network", "rm", self.network)

    def sample(self, web, api, expected_web, expected_api):
        container = docker(
            "run", "-d", "--rm", "--network", self.network, "--network-alias", "api",
            "-p", "127.0.0.1::3000", "node:22-slim", "node", "-e", FIXTURE, web, api,
        )
        self.addCleanup(docker, "rm", "-f", container)
        for _ in range(50):
            if docker("logs", container) == "ready":
                break
            time.sleep(0.1)
        else:
            self.fail("HTTP fixture did not start")
        binding = docker("port", container, "3000/tcp")
        self.assertRegex(binding, r"^127\.0\.0\.1:[0-9]+$")
        env = dict(os.environ, COMPOSE_PROJECT_NAME=self.project, WEB_PORT=binding.split(":")[1])
        result = subprocess.run([sys.executable, PROBE], env=env, capture_output=True, text=True, timeout=8)
        self.assertEqual(result.stderr, "")
        self.assertNotIn("fixture-private", result.stdout)
        record = json.loads(result.stdout)
        self.assertEqual((record["web"], record["api"]), (expected_web, expected_api))
        success = expected_web == expected_api == "ok"
        self.assertEqual(record["ok"], success)
        self.assertEqual(result.returncode, 0 if success else 1)

    def test_login_and_private_readiness(self):
        self.sample("ok", "ok", "ok", "ok")

    def test_wrong_login(self):
        self.sample("wrong-page", "ok", "bad-content", "ok")

    def test_nested_up_is_not_ready(self):
        self.sample("ok", "down", "ok", "bad-content")

    def test_wrong_media_and_invalid_json(self):
        self.sample("wrong-type", "broken", "bad-content", "bad-content")

    def test_redirect_and_unavailable_with_good_bodies(self):
        self.sample("redirect", "error", "http-302", "http-503")

    def test_shared_deadline(self):
        self.sample("stall", "stall", "timeout", "timeout")

    def test_dropped_connection_still_reports_web(self):
        self.sample("ok", "close", "ok", "client-exit-52")


if __name__ == "__main__":
    unittest.main(verbosity=2)
