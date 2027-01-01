"""Serves the stand-ins for the services on this computer. Starts with a backup the PC program made."""
import json
import pathlib
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from fakecloud import Fake

fake = Fake()
fake.approve = True


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def go(self):
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        host = self.headers["X-Host"]
        if host == "control":
            what = self.path.strip("/")
            if what == "reset":
                fake.__init__()
                fake.approve = True
            elif what == "expire":
                fake.expire = True
            elif what == "busy":
                fake.busy = 1
            elif what.startswith("load/"):          # the PC's files into a folder
                parent = what[5:]
                for p in pathlib.Path(sys.argv[1]).iterdir():
                    if p.suffix == ".dat":
                        fake.add(name=p.name, parent=fake.items[parent]["id"], data=p.read_bytes())
            code, head, out = 200, {}, json.dumps([[f["id"], f["name"]] for f in fake.items.values()]).encode()
        else:
            h = {k.title() if k.lower() != "dropbox-api-arg" else "Dropbox-API-Arg": v for k, v in self.headers.items()}
            code, head, r = fake.send(self.command, "https://" + host + self.path, h, body, 0)
            out = r.read()
        self.send_response(code)
        for k, v in head.items():
            self.send_header(k, v)
        self.send_header("Content-Length", "0" if code == 204 else str(len(out)))
        self.end_headers()
        if code != 204:
            self.wfile.write(out)

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = go

    def log_message(self, *_):
        pass


s = ThreadingHTTPServer(("127.0.0.1", 0), H)
print(s.server_port, flush=True)
s.serve_forever()
