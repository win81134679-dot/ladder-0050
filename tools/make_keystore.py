"""產生 Android release 簽章金鑰 signing/ladder-release.jks 與 signing/keystore.properties（不進版本庫）。
已經有就不動（金鑰換了就不能升級安裝）。密碼隨機產生，只寫進 keystore.properties，不印出來。
用法：python -I -X utf8 tools/make_keystore.py
"""
import os
import secrets
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SIGN = os.path.join(HERE, "..", "signing")
JKS = os.path.join(SIGN, "ladder-release.jks")
PROPS = os.path.join(SIGN, "keystore.properties")
KEYTOOL = r"C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe"


def main():
    if os.path.exists(JKS) or os.path.exists(PROPS):
        sys.exit("signing/ 已經有金鑰，不覆蓋")
    os.makedirs(SIGN, exist_ok=True)
    pw = secrets.token_urlsafe(24)
    subprocess.run([KEYTOOL, "-genkeypair", "-keystore", JKS, "-storetype", "PKCS12", "-alias", "ladder", "-keyalg", "RSA",
                    "-keysize", "4096", "-validity", "36500", "-storepass", pw, "-keypass", pw,
                    "-dname", "CN=0050 Ladder, O=Personal, C=TW"], check=True, capture_output=True)
    with open(PROPS, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(f"storeFile=ladder-release.jks\nstorePassword={pw}\nkeyAlias=ladder\nkeyPassword={pw}\n")
    with open(os.path.join(SIGN, "README.txt"), "w", encoding="utf-8", newline="\n") as fh:
        fh.write("0050 加減碼 Android 簽章金鑰。不進版本庫、靠每週備份。\n遺失就不能升級安裝：手機得先移除 App（帳戶紀錄要先匯出備份）。\n")
    print("已產生", os.path.basename(JKS), "與 keystore.properties")


if __name__ == "__main__":
    main()
