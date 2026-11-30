"""發佈前檢查 dist\：update.json 的大小與 SHA-256 跟檔案一致；手錶 APK（不在 update.json）跟 release-body.md 的表一致；
要公開的 exe／APK 裡沒有本機路徑。
用法：python -I -X utf8 tools/check_dist.py [版本資料夾名]   （預設 dist 裡最新的版本資料夾；彩排寫 0.2.3-rehearse；結束碼 0＝過）
"""
import glob
import hashlib
import json
import os
import sys
import zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
def _local_marks():
    """這台機器特有、不該出現在發佈檔裡的字串：家目錄、專案上兩層的資料夾名、git 的 email 帳號名。執行時才算，不寫進原始碼。"""
    marks = {os.path.expanduser("~")}
    parent = os.path.dirname(ROOT)
    marks.add(os.path.basename(parent))
    marks.add(os.path.join(os.path.basename(os.path.dirname(parent)), os.path.basename(parent)))
    try:
        import subprocess
        email = subprocess.run(["git", "config", "user.email"], cwd=ROOT, capture_output=True, text=True).stdout.strip()
        if email:
            marks.add(email.split("@")[0])
    except OSError:
        pass
    return sorted(m for m in marks if len(m) >= 4)


LEAKS = _local_marks()


def leaks(blob: bytes):
    found = {}
    for s in LEAKS:
        n = blob.count(s.encode("utf-8")) + blob.count(s.encode("utf-16-le"))
        if n:
            found[s] = n
    return found


def main():
    bad = 0
    base = os.path.join(ROOT, "dist")
    versions = [d for d in os.listdir(base) if os.path.isdir(os.path.join(base, d)) and d.count(".") == 2 and d.replace(".", "").isdigit()]
    ver = sys.argv[1] if len(sys.argv) > 1 else max(versions, key=lambda v: tuple(map(int, v.split("."))))
    dist = os.path.join(base, ver)
    sub = {"windows": "Windows", "android": "Android"}
    m = json.load(open(os.path.join(dist, "更新簽章", "update.json"), encoding="utf-8"))
    print(f"dist\\{ver}\\更新簽章\\update.json：", m["product"], m["version"])
    for k in ("windows", "android"):
        f = os.path.join(dist, sub[k], m[k]["file"])
        b = open(f, "rb").read()
        ok = len(b) == m[k]["size"] and hashlib.sha256(b).hexdigest() == m[k]["sha256"]
        bad += not ok
        print(f"  {k} {m[k]['file']}：大小與 SHA-256 {'一致' if ok else '不一致'}")
    targets = glob.glob(os.path.join(ROOT, "desktop", "target", "x86_64-pc-windows-msvc", "release", "*.exe"))
    for exe in targets:
        hit = leaks(open(exe, "rb").read())
        bad += bool(hit)
        print(f"  {os.path.basename(exe)}：{'沒有本機路徑' if not hit else hit}")
    apk = os.path.join(dist, "Android", m["android"]["file"])
    bad += apk_leaks(apk)
    bad += check_wear(dist)
    sys.exit(1 if bad else 0)


def apk_leaks(apk):
    with zipfile.ZipFile(apk) as z:
        hit = {}
        for name in z.namelist():
            for s, n in leaks(z.read(name)).items():
                hit[s] = hit.get(s, 0) + n
    print(f"  {os.path.basename(apk)}：{'沒有本機路徑' if not hit else hit}")
    return int(bool(hit))


def body_rows(dist):
    """release-body.md 的表：檔名 → (大小, SHA-256)。0.2.3 以前的表只有兩欄、沒有大小，回空的。"""
    rows = {}
    text = open(os.path.join(dist, "更新簽章", "release-body.md"), encoding="utf-8").read()
    for line in text.splitlines():
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if len(cells) == 3 and cells[1].isdigit():
            rows[cells[0]] = (int(cells[1]), cells[2])
    return rows


def check_wear(dist):
    """Wear\\ 裡的每支 APK 都要列在 release-body.md、大小與 SHA-256 一致、沒有本機路徑；表上列了但檔不在也算錯。"""
    files = sorted(glob.glob(os.path.join(dist, "Wear", "*.apk")))
    listed = {k: v for k, v in body_rows(dist).items() if "-wear-" in k}
    if not files and not listed:
        print("  手錶 APK：這一版沒有")
        return 0
    bad = 0
    for f in files:
        name = os.path.basename(f)
        b = open(f, "rb").read()
        want = listed.pop(name, None)
        ok = want is not None and len(b) == want[0] and hashlib.sha256(b).hexdigest() == want[1]
        bad += not ok
        print(f"  wear {name}：{'大小與 SHA-256 跟 release-body.md 一致' if ok else ('沒列在 release-body.md' if want is None else '大小或 SHA-256 跟 release-body.md 不一致')}")
        bad += apk_leaks(f)
    for name in listed:
        bad += 1
        print(f"  wear {name}：release-body.md 有列，Wear\\ 裡沒有這個檔")
    return bad


if __name__ == "__main__":
    main()
