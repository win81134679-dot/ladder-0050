"""把 127.0.0.1:<本機埠> 轉到區網裝置，連線綁乙太網卡的來源位址。

OpenVPN 推了一條同 metric 的區網路由，adb 直接連手機／手錶時封包有時走 VPN（protocol fault、offline）。
用法：python lan_relay.py <本機埠> <裝置 IP> <裝置埠> <本機乙太網 IP>
例：python lan_relay.py 15555 <手錶 IP> <配對埠> <本機 IP>；adb pair 127.0.0.1:15555 <配對碼>
"""
import socket
import sys
import threading


def pump(src, dst):
    try:
        while True:
            b = src.recv(65536)
            if not b:
                break
            dst.sendall(b)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def main():
    lport, host, port, source = int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), sys.argv[4]
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", lport))
    srv.listen(8)
    print(f"轉送 127.0.0.1:{lport} → {host}:{port}（來源 {source}）", flush=True)
    while True:
        c, _ = srv.accept()
        try:
            r = socket.create_connection((host, port), timeout=10, source_address=(source, 0))
            r.settimeout(None)
        except OSError as e:
            print(f"連不上：{e}", flush=True)
            c.close()
            continue
        threading.Thread(target=pump, args=(c, r), daemon=True).start()
        threading.Thread(target=pump, args=(r, c), daemon=True).start()


if __name__ == "__main__":
    main()
