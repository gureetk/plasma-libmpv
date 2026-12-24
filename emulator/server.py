#!/usr/bin/env python3
"""A stand-in provider for comparing libmpv versions: live MPEG-TS, HLS and files, with each way of
ending a reply that servers use. Test pictures only."""
import os, re, socket, socketserver, ssl, struct, sys, threading, time, json
CAP = os.environ["CAP"]
PORT, TLS = 9100, 9143
lock = threading.Lock()
started = {}      # id -> time of its first request
log = {}          # id -> list of (t, method, path, range, connection)
DUR = {"live.ts": 120, "low.ts": 120, "hd.ts": 60, "i50.ts": 40, "hevc.ts": 30, "ac3.ts": 60, "eac3.ts": 60}

def first(id):
    with lock:
        return started.setdefault(id, time.time())

def note(id, *what):
    with lock:
        t0 = started.setdefault(id, time.time())
        log.setdefault(id, []).append((round(time.time() - t0, 2),) + what)

def segs(kind):
    """[(name, seconds)] of an HLS set."""
    d, pl = {"hls": ("hls", "index"), "low": ("hlslow", "index"), "v": ("hlsav", "v"), "a": ("hlsav", "a"), "b": ("hlsav", "b")}[kind]
    out, dur = [], 0
    for line in open(f"{CAP}/{d}/{pl}.m3u8"):
        line = line.strip()
        if line.startswith("#EXTINF"): dur = float(line[8:].split(",")[0])
        elif line and not line.startswith("#"): out.append((f"{d}/{line}", dur))
    return out

class Handler(socketserver.BaseRequestHandler):
    def reply(self, code, ctype, body, framing, extra=""):
        """framing: len, close, h10, chunked (ended properly), cut (chunked, no last chunk), keep (length, connection kept)"""
        s = self.request
        ver = "HTTP/1.0" if framing == "h10" else "HTTP/1.1"
        h = f"{ver} {code}\r\nContent-Type: {ctype}\r\n{extra}"
        if framing in ("len", "keep"): h += f"Content-Length: {len(body)}\r\n"
        if framing in ("chunked", "cut"): h += "Transfer-Encoding: chunked\r\n"
        if framing != "keep" and framing != "h10": h += "Connection: close\r\n"
        s.sendall(h.encode() + b"\r\n")
        if framing in ("chunked", "cut"):
            for i in range(0, len(body), 16384):
                c = body[i:i + 16384]
                s.sendall(b"%x\r\n" % len(c) + c + b"\r\n")
            if framing == "chunked": s.sendall(b"0\r\n\r\n")
        else:
            s.sendall(body)

    def handle(self):
        s = self.request
        try:
            while self.one(): pass
        except (ConnectionError, socket.timeout, ssl.SSLError, OSError):
            pass

    def one(self):
        s = self.request
        s.settimeout(60)
        data = b""
        while b"\r\n\r\n" not in data:
            c = s.recv(4096)
            if not c: return False
            data += c
        head = data.split(b"\r\n\r\n")[0].decode("latin1").split("\r\n")
        method, path, _ = head[0].split(" ")
        hdr = {k.strip().lower(): v.strip() for k, v in (l.split(":", 1) for l in head[1:] if ":" in l)}
        rng = hdr.get("range")
        if path == "/quit": os._exit(0)
        if path.startswith("/log/"):
            with lock: body = json.dumps(log.get(path[5:], [])).encode()
            self.reply("200 OK", "application/json", body, "len"); return False
        parts = path.strip("/").split("/")
        id, kind, rest = parts[0], parts[1], parts[2:]
        t0 = first(id)
        note(id, method, "/" + "/".join(parts[1:]), rng, hdr.get("connection"), hdr.get("user-agent"))
        if kind == "redir":
            self.reply("302 Found", "text/plain", b"", "len", f"Location: /{id}/{'/'.join(rest)}\r\n"); return False
        if kind == "ts": return self.ts(id, t0, rest)
        if kind == "once": return self.once(id, t0, rest, rng)
        if kind == "page": return self.page(rest[0])
        if kind == "after": return self.after(id, t0, rest)
        if kind in ("hls", "vod", "event"): return self.hls(id, t0, kind, rest)
        if kind == "master": return self.master(id, rest)
        if kind == "seg":  # /seg/<framing>/<set>/<name>
            body = open(f"{CAP}/{rest[1]}/{rest[2]}", "rb").read()
            fr = rest[0]
            if rng and rng.startswith("bytes=") and fr in ("len", "keep"):
                a = int(rng[6:].split("-")[0])
                if a: body = body[a:]; self.reply("206 Partial Content", "video/mp2t", body, fr, f"Content-Range: bytes {a}-{a+len(body)-1}/{a+len(body)}\r\n"); return fr == "keep"
            self.reply("200 OK", "video/mp2t", body, fr); return fr == "keep"
        if kind == "file": return self.file(rest, rng)
        self.reply("404 Not Found", "text/plain", b"no", "len"); return False

    def file(self, rest, rng):
        """A file with byte ranges, as a movie is served."""
        s = self.request
        p = f"{CAP}/{rest[-1]}"; size = os.path.getsize(p)
        a, b = 0, size - 1
        if rng:
            m = re.match(r"bytes=(\d+)-(\d*)", rng); a = int(m[1]); b = int(m[2]) if m[2] else size - 1
            if a >= size: self.reply("416 Range Not Satisfiable", "text/plain", b"", "len", f"Content-Range: bytes */{size}\r\n"); return False
        h = f"HTTP/1.1 {'206 Partial Content' if rng else '200 OK'}\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: {b-a+1}\r\nConnection: close\r\n"
        if rng: h += f"Content-Range: bytes {a}-{b}/{size}\r\n"
        s.sendall(h.encode() + b"\r\n")
        with open(p, "rb") as f:
            f.seek(a); left = b - a + 1
            while left:
                c = f.read(min(65536, left)); s.sendall(c); left -= len(c)
        return False

    def ts(self, id, t0, rest):
        """/ts/<file>/<framing>/<drop s, 0 never>/<fin|rst|cut|last>[/<times it drops>] : a live channel, joined where it is now."""
        s = self.request
        name, framing, drop, how = rest[0], rest[1], float(rest[2]), rest[3]
        times = int(rest[4]) if len(rest) > 4 and rest[4].isdigit() else 99
        with lock: nth = sum(1 for e in log[id] if "/ts/" in e[2])
        p = f"{CAP}/{name}"; size = os.path.getsize(p); rate = size / DUR[name]
        h = ("HTTP/1.0" if framing == "h10" else "HTTP/1.1") + " 200 OK\r\nContent-Type: video/mp2t\r\n"
        if framing == "chunked": h += "Transfer-Encoding: chunked\r\nConnection: close\r\n"
        if framing == "close": h += "Connection: close\r\n"
        if framing == "biglen": h += "Content-Length: 99999999999\r\nConnection: close\r\n"
        s.sendall(h.encode() + b"\r\n")
        begin = time.time(); f = open(p, "rb")
        pos = int(max(0, (begin - t0)) * rate) // 188 * 188   # joined where it is now
        sent = 0
        while True:
            now = time.time() - begin
            if drop and now >= drop and nth <= times:
                if how == "rst": s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0)); s.close(); return False
                if how == "last" and framing == "chunked": s.sendall(b"0\r\n\r\n")
                return False
            due = int((now + 3) * rate)   # three seconds ahead, as a panel sends
            n = min(due - sent, 65800) // 188 * 188
            if n <= 0: time.sleep(0.02); continue
            f.seek((pos + sent) % (size // 188 * 188)); c = f.read(n)
            s.sendall(b"%x\r\n" % len(c) + c + b"\r\n" if framing == "chunked" else c)
            sent += len(c)

    PAGE = b"<!DOCTYPE html><html><head><title>Error</title></head><body><h1>Your subscription has expired</h1></body></html>\n"

    def page(self, framing):
        """/page/<framing> : a web page with status 200, where a stream should be."""
        self.reply("200 OK", "text/html", self.PAGE, framing); return False

    def after(self, id, t0, rest):
        """/after/<n>/<what>/<until>/<drop s>/<file> : the stream for its first n requests (0: none), dropped after drop s;
        then <what>, for requests up to number <until> (0: for ever), and the stream again after them."""
        n, what, until, drop, name = int(rest[0]), rest[1], int(rest[2]), rest[3], rest[4]
        with lock: nth = sum(1 for e in log[id] if "/after/" in e[2])
        if nth <= n: return self.ts(id, t0, [name, "close", drop, "fin"])
        if until and nth > until: return self.ts(id, t0, [name, "close", "0", "fin"])
        if what == "empty": self.reply("200 OK", "video/mp2t", b"", "close")
        elif what == "emptylen": self.reply("200 OK", "video/mp2t", b"", "len")
        elif what == "none": pass                      # taken, and closed without a word
        elif what == "hang": time.sleep(50)            # taken, and nothing said
        elif what == "page": self.page("close")
        elif what.isdigit(): self.reply(f"{what} Error", "text/plain", b"no", "len")
        return False

    def once(self, id, t0, rest, rng):
        """/once/<file>/<framing>/<seconds> : an archive's piece, sent as fast as it goes, then ended."""
        s = self.request
        name, framing, secs = rest[0], rest[1], float(rest[2])
        n = int(os.path.getsize(f"{CAP}/{name}") / DUR[name] * secs) // 188 * 188
        body = open(f"{CAP}/{name}", "rb").read(n)
        self.reply("200 OK", "video/mp2t", body, framing); return False

    def playlist(self, id, t0, kind, st, segframing):
        now = time.time() - t0
        all_ = segs(st)
        if kind == "vod": lo, hi = 0, len(all_)
        else:
            hi = min(len(all_), 5 + int(now // 2)); lo = max(0, hi - 5) if kind == "hls" else 0
        out = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:2", f"#EXT-X-MEDIA-SEQUENCE:{lo}"]
        if kind == "event": out.append("#EXT-X-PLAYLIST-TYPE:EVENT")
        for n, d in all_[lo:hi]: out += [f"#EXTINF:{d:.6f},", f"/{id}/seg/{segframing}/{n}"]
        if kind == "vod": out.append("#EXT-X-ENDLIST")
        return ("\n".join(out) + "\n").encode()

    def hls(self, id, t0, kind, rest):
        """/hls|vod|event/<set>/<playlist framing>/<segment framing>/anything"""
        body = self.playlist(id, t0, kind, rest[0], rest[2])
        ctype = "application/vnd.apple.mpegurl"
        if len(rest) > 4 and rest[4] == "octet": ctype = "application/octet-stream"
        self.reply("200 OK", ctype, body, rest[1]); return rest[1] == "keep"

    def master(self, id, rest):
        """/master/<variants|audio>/<hls|vod>/<playlist framing>/<segment framing>/x.m3u8"""
        what, kind, pf, sf = rest[0], rest[1], rest[2], rest[3]
        if what == "variants":
            out = ["#EXTM3U", "#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=320x180", f"/{id}/{kind}/low/{pf}/{sf}/index.m3u8",
                   "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=640x360", f"/{id}/{kind}/hls/{pf}/{sf}/index.m3u8"]
        else:
            out = ["#EXTM3U", f'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,URI="/{id}/{kind}/a/{pf}/{sf}/index.m3u8"',
                   f'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="French",LANGUAGE="fr",DEFAULT=NO,AUTOSELECT=YES,URI="/{id}/{kind}/b/{pf}/{sf}/index.m3u8"',
                   '#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="a"', f"/{id}/{kind}/v/{pf}/{sf}/index.m3u8"]
        self.reply("200 OK", "application/vnd.apple.mpegurl", ("\n".join(out) + "\n").encode(), pf); return pf == "keep"

class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True; daemon_threads = True; request_queue_size = 64
class TlsServer(Server):
    def get_request(self):
        c, a = super().get_request(); return ctx.wrap_socket(c, server_side=True, do_handshake_on_connect=False), a
    def handle_error(self, *a): pass

if not os.path.exists("cert.pem"):
    os.system("openssl req -x509 -newkey rsa:2048 -nodes -keyout key.pem -out cert.pem -days 30 -subj /CN=example.test 2>/dev/null")
ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.load_cert_chain("cert.pem", "key.pem")
threading.Thread(target=TlsServer(("127.0.0.1", TLS), Handler).serve_forever, daemon=True).start()
Server(("127.0.0.1", PORT), Handler).serve_forever()
