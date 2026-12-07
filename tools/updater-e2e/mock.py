# Mock GitHub releases API. Serves every release found in <root>/<tag>/{*.apk,SHA256SUMS.txt,notes.md}.
import http.server, json, os, sys, glob, time
SLOW = float(os.environ.get('SLOW_APK_SECONDS', '4'))
root, port, repo = sys.argv[1], int(sys.argv[2]), sys.argv[3]
base = f'http://127.0.0.1:{port}'
def releases():
    out = []
    for d in sorted(glob.glob(os.path.join(root, 'v*')), reverse=True):
        tag = os.path.basename(d); apk = glob.glob(d + '/*.apk')
        if not apk: continue
        notes = open(d + '/notes.md').read() if os.path.exists(d + '/notes.md') else ''
        out.append({"tag_name": tag, "draft": False, "body": notes, "assets": [
            {"name": os.path.basename(apk[0]), "size": os.path.getsize(apk[0]), "browser_download_url": f"{base}/f/{tag}/{os.path.basename(apk[0])}"},
            {"name": "SHA256SUMS.txt", "size": 1, "browser_download_url": f"{base}/f/{tag}/SHA256SUMS.txt"}]})
    return out
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        print(self.path, flush=True)
        if self.path.startswith(f'/repos/{repo}/releases'): b = json.dumps(releases()).encode()
        elif self.path.startswith('/f/'):
            p = os.path.join(root, self.path[3:])
            if not os.path.exists(p): self.send_response(404); self.end_headers(); return
            b = open(p, 'rb').read()
            if p.endswith('.apk'):
                # Like a real download: takes a few seconds, so the test can act while it runs.
                self.send_response(200); self.send_header('Content-Length', str(len(b))); self.end_headers()
                step = len(b) // 40 + 1
                for i in range(0, len(b), step): self.wfile.write(b[i:i + step]); time.sleep(SLOW / 40)
                return
        else: self.send_response(404); self.end_headers(); return
        self.send_response(200); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
    def log_message(self, *a): pass
http.server.ThreadingHTTPServer(('127.0.0.1', port), H).serve_forever()
