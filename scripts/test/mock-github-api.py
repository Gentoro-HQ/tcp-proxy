#!/usr/bin/env python3
"""A minimal in-memory stand-in for the GitHub Releases API.

Implements just enough for scripts/test/release-scripts-test.sh to drive
publish-github-release.sh and sync-tap.sh without touching the network:

  GET    /repos/{o}/{r}                          -> 200 (repo exists; tap preflight)
  GET    /repos/{o}/{r}/releases/tags/{tag}       -> 404 until created, then 200
  POST   /repos/{o}/{r}/releases                  -> 201, or 422 if it already exists
  POST   /repos/{o}/{r}/releases/{id}/assets?name=-> 201, or 422 on duplicate name
  DELETE /repos/{o}/{r}/releases/assets/{id}      -> 204
  GET    /repos/{o}/{r}/releases/assets/{id}      -> 200, raw asset bytes

Binds an ephemeral port and prints "PORT=<n>" on stdout before serving, so the
caller never has to guess a free port.
"""
import json
import re
import sys
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

STATE = {"release": None, "assets": {}, "next_id": 1000, "blobs": {}}
LOCK = threading.Lock()


def release_json():
    r = dict(STATE["release"])
    r["assets"] = [
        {"id": a["id"], "name": a["name"], "size": len(STATE["blobs"][a["id"]])}
        for a in STATE["assets"].values()
    ]
    return r


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # keep the test output clean

    def _send(self, code, body=b"", ctype="application/json"):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        with LOCK:
            m = re.match(r"^/repos/[^/]+/[^/]+/releases/assets/(\d+)$", self.path)
            if m:
                aid = int(m.group(1))
                if aid in STATE["blobs"]:
                    return self._send(200, STATE["blobs"][aid], "application/octet-stream")
                return self._send(404, '{"message":"Not Found"}')

            if re.match(r"^/repos/[^/]+/[^/]+/releases/tags/", self.path):
                if STATE["release"] is None:
                    return self._send(404, '{"message":"Not Found"}')
                return self._send(200, json.dumps(release_json()))

            if re.match(r"^/repos/[^/]+/[^/]+$", self.path):
                return self._send(200, '{"full_name":"mock/repo"}')

            return self._send(404, '{"message":"Not Found"}')

    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        data = self.rfile.read(length)
        with LOCK:
            if re.match(r"^/repos/[^/]+/[^/]+/releases$", self.path):
                if STATE["release"] is not None:
                    return self._send(422, '{"message":"already_exists"}')
                STATE["release"] = {"id": 42, "tag_name": json.loads(data)["tag_name"]}
                return self._send(201, json.dumps(release_json()))

            m = re.match(r"^/repos/[^/]+/[^/]+/releases/(\d+)/assets\?name=(.+)$", self.path)
            if m:
                name = m.group(2)
                if name in STATE["assets"]:
                    return self._send(422, '{"message":"already_exists"}')
                aid = STATE["next_id"]
                STATE["next_id"] += 1
                STATE["assets"][name] = {"id": aid, "name": name}
                STATE["blobs"][aid] = data
                return self._send(201, json.dumps({"id": aid, "name": name}))

            return self._send(404, '{"message":"Not Found"}')

    def do_DELETE(self):
        with LOCK:
            m = re.match(r"^/repos/[^/]+/[^/]+/releases/assets/(\d+)$", self.path)
            if m:
                aid = int(m.group(1))
                for name, asset in list(STATE["assets"].items()):
                    if asset["id"] == aid:
                        del STATE["assets"][name]
                STATE["blobs"].pop(aid, None)
                return self._send(204)
            return self._send(404, '{"message":"Not Found"}')


def main():
    server = HTTPServer(("127.0.0.1", 0), Handler)
    print(f"PORT={server.server_port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
