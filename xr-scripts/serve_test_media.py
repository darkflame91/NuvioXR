#!/usr/bin/env python3
"""NuvioXR local test-media server (stdlib only).

Serves $XR_TEST_MEDIA_DIR (default ~/NuvioXR-test-media/media) with HEAD + single-range GET support and a
generated /manifest.json (xr-scripts/catalog.json merged with real file sizes; missing files flagged).
The headset reaches it through `adb reverse tcp:8765 tcp:8765`, so the default bind is 127.0.0.1.
"""
import argparse
import html
import json
import mimetypes
import os
import re
import sys
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
CATALOG = os.path.join(HERE, "catalog.json")
TYPES = {
    ".mp4": "video/mp4", ".m4v": "video/mp4", ".mkv": "video/x-matroska", ".mov": "video/quicktime",
    ".m2ts": "video/mp2t", ".mts": "video/mp2t", ".ts": "video/mp2t", ".ssif": "video/mp2t",
    ".srt": "application/x-subrip", ".ass": "text/x-ssa", ".ssa": "text/x-ssa", ".sup": "application/octet-stream",
    ".json": "application/json", ".264": "video/h264", ".hevc": "video/hevc", ".png": "image/png", ".webm": "video/webm",
}
RANGE_RE = re.compile(r"^bytes=(\d*)-(\d*)$")


def build_manifest(root):
    try:
        cat = json.load(open(CATALOG))
    except Exception as e:
        cat = {"items": []}
        print("warning: cannot read catalog.json: %s" % e, file=sys.stderr)
    items = []
    for it in cat.get("items", []):
        it = dict(it)
        p = os.path.join(root, it["path"])
        if os.path.isfile(p):
            it["size"] = os.path.getsize(p)
            it["url"] = "/" + urllib.parse.quote(it["path"])
        else:
            it["missing"] = True
        items.append(it)
    return {"version": cat.get("version", 1), "items": items,
            "missing": sum(1 for i in items if i.get("missing"))}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    root = "."
    server_version = "NuvioXRTestMedia/1"

    def log_message(self, fmt, *args):
        if not getattr(self.server, "quiet", False):
            sys.stderr.write("%s %s\n" % (self.address_string(), fmt % args))

    def _send(self, code, body=b"", ctype="text/plain", extra=None, head=False):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if not head and body:
            self.wfile.write(body)

    def _resolve(self):
        path = urllib.parse.unquote(urllib.parse.urlsplit(self.path).path)
        full = os.path.realpath(os.path.join(self.root, path.lstrip("/")))
        base = os.path.realpath(self.root)
        if full != base and not full.startswith(base + os.sep):
            return path, None
        return path, full

    def _handle(self, head):
        path, full = self._resolve()
        if path in ("/manifest.json", "/manifest"):
            body = json.dumps(build_manifest(self.root), indent=1).encode()
            return self._send(200, body, "application/json", {"Cache-Control": "no-store", "Accept-Ranges": "none"}, head)
        if full is None:
            return self._send(403, b"forbidden\n", head=head)
        if os.path.isdir(full):
            names = sorted(os.listdir(full))
            page = "<html><body><ul>%s</ul></body></html>" % "".join(
                '<li><a href="%s">%s</a></li>' % (html.escape(urllib.parse.quote(path.rstrip("/") + "/" + n), quote=True), html.escape(n)) for n in names)
            return self._send(200, page.encode(), "text/html", head=head)
        if not os.path.isfile(full):
            return self._send(404, b"not found\n", head=head)
        size = os.path.getsize(full)
        ctype = TYPES.get(os.path.splitext(full)[1].lower()) or mimetypes.guess_type(full)[0] or "application/octet-stream"
        hdr = {"Accept-Ranges": "bytes"}
        rng = self.headers.get("Range")
        start, end, code = 0, size - 1, 200
        if rng:
            m = RANGE_RE.match(rng.strip())
            if not m or (m.group(1) == "" and m.group(2) == ""):
                return self._send(416, b"", extra={"Content-Range": "bytes */%d" % size}, head=head)
            if m.group(1) == "":  # suffix range
                n = int(m.group(2))
                if n == 0:
                    return self._send(416, b"", extra={"Content-Range": "bytes */%d" % size}, head=head)
                start, end = max(0, size - n), size - 1
            else:
                start = int(m.group(1))
                end = int(m.group(2)) if m.group(2) else size - 1
                if start >= size or end < start:
                    return self._send(416, b"", extra={"Content-Range": "bytes */%d" % size}, head=head)
                end = min(end, size - 1)
            code = 206
            hdr["Content-Range"] = "bytes %d-%d/%d" % (start, end, size)
        length = end - start + 1 if size else 0
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(length))
        for k, v in hdr.items():
            self.send_header(k, v)
        self.end_headers()
        if head or length == 0:
            return
        try:
            with open(full, "rb") as f:
                f.seek(start)
                left = length
                while left > 0:
                    chunk = f.read(min(1 << 20, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def do_GET(self):
        self._handle(False)

    def do_HEAD(self):
        self._handle(True)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dir", default=os.environ.get("XR_TEST_MEDIA_DIR") or os.path.expanduser("~/NuvioXR-test-media/media"))
    ap.add_argument("--port", type=int, default=int(os.environ.get("XR_TEST_PORT", "8765")))
    ap.add_argument("--bind", default="127.0.0.1", help="127.0.0.1 (adb reverse) or 0.0.0.0 (LAN)")
    ap.add_argument("--quiet", action="store_true")
    a = ap.parse_args()
    Handler.root = os.path.abspath(os.path.expanduser(a.dir))
    if not os.path.isdir(Handler.root):
        sys.exit("media dir not found: %s (run xr-scripts/make_test_media.sh)" % Handler.root)
    srv = ThreadingHTTPServer((a.bind, a.port), Handler)
    srv.daemon_threads = True
    srv.quiet = a.quiet
    m = build_manifest(Handler.root)
    print("serving %s on http://%s:%d/  (%d catalog items, %d missing)" % (Handler.root, a.bind, a.port, len(m["items"]), m["missing"]), flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
