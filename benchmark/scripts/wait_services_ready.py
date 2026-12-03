import socket
import sys
import time
import urllib.request


def tcp_open(port: int) -> bool:
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=1.0):
            return True
    except OSError:
        return False


def http_get(url: str) -> str:
    try:
        with urllib.request.urlopen(url, timeout=3.0) as resp:
            return f"HTTP {resp.status} {resp.read().decode('utf-8', errors='ignore')[:120]}"
    except Exception as e:
        return f"ERR {e}"


def main():
    ports = [
        ("merchant-admin", 10010, "http://127.0.0.1:10010/api/merchant-admin/coupon-template/page?current=1&size=1"),
        ("engine", 10020, "http://127.0.0.1:10020/api/benchmark/health"),
        ("settlement", 10030, "http://127.0.0.1:10030/api/benchmark/health"),
        ("distribution", 10040, None),
    ]
    deadline = time.time() + 90
    while time.time() < deadline:
        if all(tcp_open(p) for _, p, _ in ports):
            break
        time.sleep(2)

    all_ok = True
    print("=== SPRING BOOT SERVICES CONNECTIVITY CHECK ===")
    for name, port, url in ports:
        is_up = tcp_open(port)
        detail = http_get(url) if (is_up and url) else ("TCP_LISTEN_OK" if is_up else "DOWN")
        print(f"{name:15s} port={port} tcp={'UP' if is_up else 'DOWN'} check={detail}")
        if not is_up:
            all_ok = False
    if not all_ok:
        sys.exit(1)


if __name__ == "__main__":
    main()
