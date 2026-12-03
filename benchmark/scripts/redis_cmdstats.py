import subprocess
import sys


def run_redis(*args: str) -> str:
    cmd = ["docker", "exec", "onecoupon-bench-redis", "redis-cli", "-a", "123456", "--no-auth-warning", *args]
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    if res.returncode != 0:
        raise RuntimeError(f"Redis error: {res.stderr}")
    return res.stdout.strip()


def main():
    action = sys.argv[1] if len(sys.argv) > 1 else "show"
    if action == "reset":
        print(run_redis("CONFIG", "RESETSTAT"))
    else:
        print("=== REDIS INFO stats (RTT / IO syscalls) ===")
        stats = run_redis("INFO", "stats")
        for line in stats.splitlines():
            if any(line.startswith(k) for k in (
                "total_commands_processed:",
                "total_reads_processed:",
                "total_writes_processed:",
                "total_net_input_bytes:",
                "total_net_output_bytes:",
            )):
                print(line)
        print("=== REDIS INFO commandstats ===")
        out = run_redis("INFO", "commandstats")
        for line in out.splitlines():
            if any(k in line for k in ("cmdstat_zrange", "cmdstat_hgetall", "cmdstat_eval", "cmdstat_zadd", "cmdstat_hmset")):
                print(line)


if __name__ == "__main__":
    main()
