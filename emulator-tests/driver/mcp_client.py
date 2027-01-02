"""An MCP client outside the phone, connecting the way a cloud AI client does.

Everything goes through the relay's port 443 with the integration's hostname as
TLS SNI. The certificate must be the one the app got at sign-up: only the run's
own CA is trusted, and the hostname is checked.
"""

import base64
import hashlib
import http.client
import json
import re
import secrets
import socket
import ssl
import time
import urllib.parse

REDIRECT = "http://127.0.0.1:1/callback"


class McpClient:
    def __init__(self, url, ca_pem):
        parsed = urllib.parse.urlsplit(url)
        self.host, self.path = parsed.hostname, parsed.path
        self.context = ssl.create_default_context(cafile=str(ca_pem))
        self.token = self.session = None
        self.calls = 0

    def request(self, method, path, body=None, headers=None):
        """One request on a fresh connection; returns (status, headers, text)."""
        connection = http.client.HTTPSConnection(self.host, context=self.context, timeout=60)
        # The name exists only in the emulator's DNS; here the relay is local.
        connection._create_connection = lambda address, *args, **kwargs: (  # noqa: SLF001
            socket.create_connection(("127.0.0.1", address[1]), timeout=60))
        try:
            connection.request(method, path, body, headers or {})
            response = connection.getresponse()
            return response.status, response.headers, response.read().decode()
        finally:
            connection.close()

    def _json(self, method, path, body=None, headers=None, expect=200):
        status, _, text = self.request(method, path, body, headers)
        if status != expect:
            raise AssertionError(f"{method} {path.split('?')[0]}: {status} {text[:500]}")
        return json.loads(text)

    def discover(self):
        metadata = self._json("GET", "/.well-known/oauth-authorization-server")
        if metadata["authorization_endpoint"] != f"https://{self.host}/authorize":
            raise AssertionError(f"wrong metadata: {metadata}")

    def begin_authorization(self, name):
        """Registers and opens the sign-in page; returns the code it shows."""
        client = self._json(
            "POST", "/register", json.dumps({"client_name": name, "redirect_uris": [REDIRECT]}),
            {"Content-Type": "application/json"}, expect=201)
        self.verifier = secrets.token_urlsafe(48)
        challenge = base64.urlsafe_b64encode(
            hashlib.sha256(self.verifier.encode()).digest()).rstrip(b"=").decode()
        self.state = secrets.token_urlsafe(16)
        query = urllib.parse.urlencode({
            "response_type": "code", "client_id": client["client_id"],
            "code_challenge": challenge, "code_challenge_method": "S256",
            "redirect_uri": REDIRECT, "state": self.state,
        })
        status, _, page = self.request("GET", f"/authorize?{query}")
        request_id = re.search(r"request_id=([\w-]+)", page)
        code = re.search(r'<div class="code">([^<]+)</div>', page)
        if status != 200 or not request_id or not code:
            raise AssertionError(f"/authorize: {status} {page[:500]}")
        self.request_id = request_id.group(1)
        return code.group(1)

    def authorization_status(self):
        return self._json("GET", f"/authorize/status?request_id={self.request_id}")

    def finish_authorization(self, timeout=30):
        """Waits for the approval on the phone, then trades the code for a token."""
        deadline = time.monotonic() + timeout
        while (answer := self.authorization_status()).get("code") is None:
            if time.monotonic() > deadline:
                raise AssertionError(f"never approved: {answer}")
            time.sleep(1)
        if answer["state"] != self.state:
            raise AssertionError("the OAuth state came back changed")
        body = urllib.parse.urlencode({
            "grant_type": "authorization_code", "code": answer["code"],
            "redirect_uri": REDIRECT, "code_verifier": self.verifier,
        })
        self.token = self._json(
            "POST", "/token", body,
            {"Content-Type": "application/x-www-form-urlencoded"})["access_token"]

    def rpc(self, method, params=None, notification=False):
        """Returns (HTTP status, JSON-RPC result or None)."""
        message = {"jsonrpc": "2.0", "method": method, "params": params or {}}
        if not notification:
            self.calls += 1
            message["id"] = self.calls
        headers = {"Content-Type": "application/json",
                   "Accept": "application/json, text/event-stream"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        if self.session:
            headers["Mcp-Session-Id"] = self.session
        status, answer, text = self.request("POST", self.path, json.dumps(message), headers)
        self.session = answer.get("Mcp-Session-Id") or self.session
        if status >= 300 or notification:
            return status, None
        event = re.search(r"^data: ?(.*)$", text, re.MULTILINE)
        reply = json.loads(event.group(1) if event else text)
        if "error" in reply:
            raise AssertionError(f"{method}: {reply['error']}")
        return status, reply["result"]

    def initialize(self):
        status, result = self.rpc("initialize", {
            "protocolVersion": "2025-03-26", "capabilities": {},
            "clientInfo": {"name": "emulator-e2e", "version": "1"},
        })
        if status != 200:
            raise AssertionError(f"initialize: {status}")
        self.rpc("notifications/initialized", notification=True)
        return result

    def tool(self, name, **arguments):
        status, result = self.rpc("tools/call", {"name": name, "arguments": arguments})
        if status != 200 or result.get("isError"):
            raise AssertionError(f"{name}: {status} {result}")
        return json.loads(result["content"][0]["text"])
