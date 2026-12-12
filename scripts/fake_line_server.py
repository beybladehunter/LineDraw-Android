#!/usr/bin/env python3
"""本機假 LINE（只供開發驗證，不連任何真實 LINE 端點）。

模擬：授權頁（直接 302 回 redirect_uri）、token 端點（驗證 PKCE）、優惠券 API（GET 狀態／POST 抽選），
並模擬 Akamai 對「沒有 Content-Length 的 POST」回 411。可用 /_ctl 程式化回 503／401／逾時。

用法：python3 scripts/fake_line_server.py [port]      （預設 18765；模擬器以 http://10.0.2.2:PORT 連入）
控制：curl -s localhost:18765/_ctl -d '{"script":["503","503","win:WON"],"sub":"Utest","life":3600}'
      script 項目：503｜502｜401｜400｜win:WON｜win:LOST｜hang:WON:3000（先處理再延遲回應）
狀態：curl -s localhost:18765/_state
"""
import base64, hashlib, json, sys, threading, time, urllib.parse, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOCK = threading.Lock()
STATE = {"sub": "Ufake0001", "life": 3600, "name": "測試帳號", "default": "LOST", "script": [], "drawn": {}, "posts": [], "gets": 0, "tokens": {}, "codes": {}, "revoked": []}

def b64(b): return base64.urlsafe_b64encode(b).rstrip(b"=").decode()
def jwt(sub, exp, name): return b64(b'{"alg":"none"}') + "." + b64(json.dumps({"sub": sub, "exp": exp, "iat": exp - 3600, "name": name}, ensure_ascii=False).encode()) + ".c2ln"

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def send(self, code, body="", ctype="application/json", extra=None):
        data = body.encode() if isinstance(body, str) else body
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(data)))
        for k, v in (extra or {}).items(): self.send_header(k, v)
        self.end_headers(); self.wfile.write(data)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path); q = dict(urllib.parse.parse_qsl(u.query))
        if u.path == "/_state":
            with LOCK: return self.send(200, json.dumps({k: STATE[k] for k in ("posts", "gets", "drawn", "script", "sub")}))
        if u.path == "/oauth2/v2.1/authorize":
            with LOCK:
                code = "FAKECODE" + uuid.uuid4().hex[:12]
                STATE["codes"][code] = {"challenge": q.get("code_challenge", ""), "sub": STATE["sub"], "life": STATE["life"], "name": STATE["name"]}
            loc = q["redirect_uri"].split("?")[0] + "?liff.state=%2Fc%2FX&code=" + code + "&state=" + q["state"]
            return self.send(302, "", "text/plain", {"Location": loc})
        if u.path.startswith("/api/v2/coupon/"):
            key = u.path.split("/")[4]
            if not self.authed(): return self.send(401, '{"message":"Invalid idToken"}')
            with LOCK:
                STATE["gets"] += 1
                st = STATE["drawn"].get(key)
            return self.send(200, json.dumps({"title": "假伺服器活動 " + key[:6], "isLottery": True, "maxTicketPerUser": 1, "bot": {"name": "測試店"}, "userStats": {"lotteryStatus": st}}, ensure_ascii=False), extra={"Date": time.strftime("%a, %d %b %Y %H:%M:%S GMT", time.gmtime())})
        self.send(404, "{}")

    def authed(self):
        t = (self.headers.get("Authorization") or "").replace("Bearer ", "")
        with LOCK: exp = STATE["tokens"].get(t); rev = t in STATE["revoked"]
        return exp is not None and exp > time.time() * 1000 and not rev

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        if u.path == "/_ctl":
            n = int(self.headers.get("Content-Length") or 0); d = json.loads(self.rfile.read(n) or b"{}")
            with LOCK:
                for k in ("sub", "life", "name", "default"):
                    if k in d: STATE[k] = d[k]
                if "script" in d: STATE["script"] = list(d["script"])
                if d.get("revoke"): STATE["revoked"] += list(STATE["tokens"].keys())
                if d.get("reset"): STATE["posts"].clear(); STATE["drawn"].clear(); STATE["gets"] = 0; STATE["revoked"].clear()
            return self.send(200, "{}")
        if u.path == "/oauth2/v2.1/token":
            n = int(self.headers.get("Content-Length") or 0); f = dict(urllib.parse.parse_qsl(self.rfile.read(n).decode()))
            with LOCK: info = STATE["codes"].pop(f.get("code", ""), None)
            ok = (info and f.get("grant_type") == "authorization_code" and f.get("client_id") == "1654883387" and f.get("appId") == "1654883387-DxN9w07M"
                  and f.get("id_token_key_type") == "JWK" and b64(hashlib.sha256(f.get("code_verifier", "").encode()).digest()) == info["challenge"])
            if not ok: return self.send(400, '{"error":"invalid_grant"}')
            exp = int(time.time()) + int(info["life"]); t = jwt(info["sub"], exp, info["name"])
            with LOCK: STATE["tokens"][t] = exp * 1000
            return self.send(200, json.dumps({"access_token": "AT", "refresh_token": "RT", "expires_in": 43200, "id_token": t}))
        if u.path.startswith("/api/v2/coupon/") and u.path.endswith("/draw"):
            key = u.path.split("/")[4]
            if not self.authed(): self.rfile.read(int(self.headers.get("Content-Length") or 0)); return self.send(401, '{"message":"Invalid idToken"}')
            cl = self.headers.get("Content-Length")
            with LOCK: STATE["posts"].append({"key": key, "at": time.time(), "contentLength": cl})
            if cl is None: return self.send(411, "Length Required", "text/plain")
            self.rfile.read(int(cl))
            with LOCK: act = STATE["script"].pop(0) if STATE["script"] else "win:" + STATE["default"]
            hdr = {"Date": time.strftime("%a, %d %b %Y %H:%M:%S GMT", time.gmtime())}
            if act.isdigit(): return self.send(int(act), json.dumps({"message": "scripted " + act}), extra=hdr)
            parts = act.split(":")
            if parts[0] == "hang":
                with LOCK: STATE["drawn"].setdefault(key, parts[1])
                time.sleep(int(parts[2]) / 1000)
            else:
                with LOCK: STATE["drawn"].setdefault(key, parts[1])
            with LOCK: res = STATE["drawn"][key]
            return self.send(200, json.dumps({"lotteryStatus": res, "userTicketId": "T-" + key[:4]}), extra=hdr)
        self.send(404, "{}")

if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 18765
    ThreadingHTTPServer(("0.0.0.0", port), H).serve_forever()
