import json
import subprocess
import sys


def run_mysql(sql: str) -> str:
    cmd = ["docker", "exec", "onecoupon-bench-mysql", "mysql", "-uroot", "-proot", "-N", "-B", "-e", sql]
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    if res.returncode != 0:
        raise RuntimeError(f"MySQL error: {res.stderr}")
    return res.stdout.strip()


def run_redis(*args: str) -> str:
    cmd = ["docker", "exec", "onecoupon-bench-redis", "redis-cli", "-a", "123456", "--no-auth-warning", *args]
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    if res.returncode != 0:
        raise RuntimeError(f"Redis error: {res.stderr}")
    return res.stdout.strip()


def build_union_sql_user_coupon(template_id: int) -> str:
    parts = []
    for i in range(16):
        parts.append(
            f"SELECT user_id, coupon_template_id, receive_count, id FROM one_coupon_0.t_user_coupon_{i} WHERE coupon_template_id = {template_id}"
        )
    for i in range(16, 32):
        parts.append(
            f"SELECT user_id, coupon_template_id, receive_count, id FROM one_coupon_1.t_user_coupon_{i} WHERE coupon_template_id = {template_id}"
        )
    return " UNION ALL ".join(parts)


def build_union_sql_template(template_id: int) -> str:
    parts = []
    for i in range(8):
        parts.append(
            f"SELECT 'one_coupon_0.t_coupon_template_{i}' AS tbl, id, shop_number, name, stock, status FROM one_coupon_0.t_coupon_template_{i} WHERE id = {template_id}"
        )
    for i in range(8, 16):
        parts.append(
            f"SELECT 'one_coupon_1.t_coupon_template_{i}' AS tbl, id, shop_number, name, stock, status FROM one_coupon_1.t_coupon_template_{i} WHERE id = {template_id}"
        )
    return " UNION ALL ".join(parts)


def main():
    if len(sys.argv) < 2:
        print("Usage: verify_exp1_db.py <coupon_template_id> [expected_stock]")
        sys.exit(2)
    template_id = int(sys.argv[1])
    expected = int(sys.argv[2]) if len(sys.argv) > 2 else 100

    union_uc = build_union_sql_user_coupon(template_id)
    union_tpl = build_union_sql_template(template_id)

    summary_sql = f"""
    SELECT
        COUNT(*) AS total_rows,
        COUNT(DISTINCT user_id) AS distinct_users,
        COALESCE(MAX(user_cnt), 0) AS max_per_user,
        SUM(CASE WHEN user_cnt > 1 THEN 1 ELSE 0 END) AS duplicate_users_count
    FROM (
        SELECT user_id, COUNT(*) AS user_cnt
        FROM ({union_uc}) AS all_uc
        GROUP BY user_id
    ) AS grouped;
    """

    total_sql = f"SELECT COUNT(*), COUNT(DISTINCT user_id) FROM ({union_uc}) AS all_uc;"
    dup_sql = f"SELECT user_id, COUNT(*) AS cnt FROM ({union_uc}) AS all_uc GROUP BY user_id HAVING COUNT(*) > 1;"
    shard_dist_sql = " UNION ALL ".join(
        [f"SELECT 'one_coupon_0.t_user_coupon_{i}' AS tbl, COUNT(*) AS cnt FROM one_coupon_0.t_user_coupon_{i} WHERE coupon_template_id={template_id}" for i in range(16)]
        + [f"SELECT 'one_coupon_1.t_user_coupon_{i}' AS tbl, COUNT(*) AS cnt FROM one_coupon_1.t_user_coupon_{i} WHERE coupon_template_id={template_id}" for i in range(16, 32)]
    )
    shard_dist_sql = f"SELECT tbl, cnt FROM ({shard_dist_sql}) s WHERE cnt > 0 ORDER BY tbl;"

    tpl_out = run_mysql(union_tpl)
    total_out = run_mysql(total_sql)
    dup_out = run_mysql(dup_sql)
    shard_out = run_mysql(shard_dist_sql)
    redis_stock = run_redis("HGET", f"one-coupon_engine:template:{template_id}", "stock")

    total_rows, distinct_users = [int(x) for x in total_out.split("\t")] if total_out else (0, 0)
    dup_lines = [line for line in dup_out.splitlines() if line.strip()]

    print("=== EXPERIMENT 1 DB & REDIS CONSISTENCY CHECK ===")
    print(f"COUPON_TEMPLATE_ID={template_id}")
    print(f"EXPECTED_ISSUED={expected}")
    print("--- 1. Template Row Across All 16 Shards ---")
    print("table\tid\tshop_number\tname\tremaining_stock\tstatus")
    print(tpl_out)
    print("--- 2. Issued User Coupons Across All 32 Shards (one_coupon_0.t_user_coupon_0..15 + one_coupon_1.t_user_coupon_16..31) ---")
    print(f"TOTAL_ISSUED_ROWS={total_rows}")
    print(f"DISTINCT_USERS={distinct_users}")
    print(f"DUPLICATE_USER_GROUPS={len(dup_lines)}")
    if dup_lines:
        print("DUPLICATES:")
        print("\n".join(dup_lines))
    print("--- 3. Redis Cache Stock ---")
    print(f"REDIS_STOCK={redis_stock}")
    print("--- 4. Non-Empty User Coupon Shards Distribution ---")
    print("shard_table\trows")
    print(shard_out)

    remaining_stock = int(tpl_out.split("\t")[4]) if tpl_out else -1
    passed = (total_rows == expected) and (distinct_users == expected) and (len(dup_lines) == 0) and (remaining_stock == 0)
    print(f"CONSISTENCY_VERDICT={'PASS (0 oversell, 0 duplicate)' if passed else 'FAIL'}")
    if not passed:
        sys.exit(1)


if __name__ == "__main__":
    main()
