"""把 FinLab／富果 的金鑰從 .env 載進環境變數（不印值），再跑指定的指令（gradle 或 cargo 的 live 測試）。
用法：python -I -X utf8 tools/run_live.py gradle   # Android 的 *Live* 測試
      python -I -X utf8 tools/run_live.py cargo    # Rust 的 live 測試
      python -I -X utf8 tools/run_live.py -- <任意指令…>
"""
import glob
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, ".."))
LOCAL_LIST = os.path.join(HERE, "env_files.local.txt")


def env_files():
    """.env 的位置是本機的事，不進版本庫：LADDER_ENV_FILES（以 ; 分隔）或 tools/env_files.local.txt（一行一個）。"""
    out = [p for p in os.environ.get("LADDER_ENV_FILES", "").split(os.pathsep) if p]
    if os.path.exists(LOCAL_LIST):
        with open(LOCAL_LIST, encoding="utf-8") as f:
            out += [l.strip() for l in f if l.strip() and not l.startswith("#")]
    return out


ENVS = {"finlab_token": None, "fugle_api_key": None}


def load(name, paths):
    if os.environ.get(name):
        return True
    for p in paths:
        if not os.path.exists(p):
            continue
        with open(p, encoding="utf-8") as f:
            for line in f:
                m = re.match(rf"\s*{name}\s*=\s*(.*)$", line, re.I)
                if m:
                    os.environ[name] = m.group(1).strip().strip('"').strip("'")
                    return True
    return False


def main():
    for k in ENVS:
        v = env_files()
        print(f"{k}: {'已載入' if load(k, v) else '找不到'}")
    env = dict(os.environ)
    env.setdefault("JAVA_HOME", r"C:\Program Files\Android\Android Studio\jbr")
    env.setdefault("ANDROID_HOME", os.path.join(os.environ["LOCALAPPDATA"], "Android", "Sdk"))
    mode = sys.argv[1] if len(sys.argv) > 1 else "gradle"
    if mode == "gradle":
        cwd = os.path.join(ROOT, "android")
        cmd = [os.path.join(cwd, "gradlew.bat"), ":app:testDebugUnitTest", "--tests", "*Live*", "--rerun", "-q"]
    elif mode == "cargo":
        cwd = os.path.join(ROOT, "desktop")
        cmd = ["cargo", "test", "-q", "-p", "ladder-core", "--test", "finlab", "live", "--", "--nocapture"]
    else:
        cwd, cmd = ROOT, sys.argv[2:]
    rc = subprocess.call(cmd, cwd=cwd, env=env)
    if mode == "cargo" and rc == 0:
        cli = ["cargo", "run", "-q", "-p", "ladder-cli", "--"]
        print("\n== 真資料抓進快取，再算下一步與 2008 起的模擬（跟 TradingView 同一天對） ==")
        rc = subprocess.call(cli + ["fetch"], cwd=cwd, env=env)
        if rc == 0:
            subprocess.call(cli + ["next"], cwd=cwd, env=env)
            out = subprocess.run(cli + ["sim"], cwd=cwd, env=env, capture_output=True, text=True, encoding="utf-8", errors="replace")
            print("\n".join(out.stdout.splitlines()[-8:]) or out.stderr[-800:])
    if mode == "gradle":
        subprocess.call([os.path.join(cwd, "gradlew.bat"), "--stop", "-q"], cwd=cwd, env=env)
        for x in glob.glob(os.path.expanduser(r"~\.ladder-build\app\test-results\testDebugUnitTest\TEST-*Live*.xml")):
            s = open(x, encoding="utf-8").read()
            print(os.path.basename(x), re.search(r'tests="\d+" skipped="\d+" failures="\d+" errors="\d+"', s).group(0))
            for line in re.findall(r"LIVE[^\r\n]*", s):
                print("  ", line)
            for m in re.findall(r"<failure[^>]*>([^<]{0,400})", s):
                print("  失敗:", m)
    sys.exit(rc)


if __name__ == "__main__":
    main()
