"""量 FinLab 原始 API：每個表的簽名網址、檔案大小、配額。token 只載入成變數，不印。"""
import json
import os
import sys
import time
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from run_live import env_files  # noqa: E402

CANDS = env_files()
tok = os.environ.get("finlab_token")
for p in CANDS:
    if tok or not os.path.exists(p):
        continue
    with open(p, encoding="utf-8") as f:
        for line in f:
            if line.strip().lower().startswith("finlab_token="):
                tok = line.split("=", 1)[1].strip().strip('"').strip("'")
if not tok:
    sys.exit("找不到 finlab token")
tok = tok[:64]
print("token 長度", len(tok))

GCF = "https://asia-east2-fdata-299302.cloudfunctions.net/auth_generate_data_url"
UA = "Mozilla/5.0"


def signed(blob):
    body = urllib.parse.urlencode({"bucket_name": "finlab_tw_stock_item", "blob_name": blob, "api_token": tok}).encode()
    req = urllib.request.Request(GCF, data=body, method="POST")
    req.add_header("Content-Type", "application/x-www-form-urlencoded")
    req.add_header("User-Agent", UA)
    t = time.time()
    with urllib.request.urlopen(req, timeout=30) as r:
        d = json.loads(r.read().decode())
    d["_ms"] = int((time.time() - t) * 1000)
    return d


def head(url):
    req = urllib.request.Request(url, method="HEAD")
    req.add_header("User-Agent", UA)
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.headers.get("Content-Length"), r.headers.get("Content-Type"), r.headers.get("Last-Modified")


for blob in sys.argv[1:] or ["etl#adj_close.feather", "price#收盤價.feather", "price#開盤價.feather"]:
    d = signed(blob)
    meta = {k: v for k, v in d.items() if k != "url"}
    print(blob, meta)
    if "url" in d:
        u = d["url"]
        print("  host:", urllib.parse.urlparse(u).netloc, " 參數:", sorted(urllib.parse.parse_qs(urllib.parse.urlparse(u).query).keys()))
        print("  HEAD:", head(u))
        if os.environ.get("PROBE_DL") == blob:
            out = os.path.join(os.path.dirname(__file__), "probe.feather")
            req = urllib.request.Request(u)
            req.add_header("User-Agent", UA)
            with urllib.request.urlopen(req, timeout=120) as r, open(out, "wb") as f:
                f.write(r.read())
            print("  下載", os.path.getsize(out), "bytes →", out)
