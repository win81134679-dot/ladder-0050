"""decisions.tsv 寫一列（包 pstack 的 log_decision.py，避免每次打長路徑）。
用法：python tools/log.py <phase> <decision> <why> <evidence> <result>
"""
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
LOG = os.path.join(HERE, "..", "decisions.tsv")
SCRIPT = os.path.expanduser(r"~\.claude\skills\pstack\scripts\log_decision.py")
sys.exit(subprocess.call([sys.executable, "-I", "-X", "utf8", SCRIPT, LOG, *sys.argv[1:]]))
