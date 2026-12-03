import json
import subprocess
import sys
import time
import urllib.request


def run_redis(*args: str) -> str:
    cmd = ["docker", "exec", "onecoupon-bench-redis", "redis-cli", "-a", "123456", "--no-auth-warning", *args]
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    if res.returncode != 0:
        raise RuntimeError(f"Redis error: {res.stderr}")
    return res.stdout.strip()


def post_json(url: str, payload: dict) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main():
    user_id = sys.argv[1] if len(sys.argv) > 1 else "1810518709471555585"
    coupon_count = int(sys.argv[2]) if len(sys.argv) > 2 else 50
    merchant_url = "http://127.0.0.1:10010/api/merchant-admin/coupon-template/create"

    # Clean existing user coupon ZSet for test user so we have exact `coupon_count` coupons
    zset_key = f"one-coupon_engine:user-template-list:{user_id}"
    run_redis("DEL", zset_key)

    now_ts = time.time()
    start_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(now_ts - 600))
    end_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(now_ts + 24 * 3600))

    created_ids = []
    # Create diverse realistic mix of 50 coupons:
    # - 15 full-store instant discount (type=0, target=1)
    # - 15 full-store threshold discount (type=1, target=1, some eligible & some ineligible for orderAmount=300)
    # - 10 full-store percentage discount (type=2, target=1)
    # - 10 product-specific coupons (type=1/0, target=0, matching goods G001..G005 + non-matching G999)
    for idx in range(coupon_count):
        if idx < 15:
            target, goods, ctype = 1, "", 0
            consume_rule = json.dumps({
                "termsOfUse": 0,
                "maximumDiscountAmount": 5 + idx,
                "explanationOfUnmetConditions": "无门槛立减",
                "validityPeriod": "24",
            }, ensure_ascii=False)
        elif idx < 30:
            target, goods, ctype = 1, "", 1
            terms = 100 + (idx - 15) * 25  # ranges 100..450 -> mix of available/unavailable at orderAmount=300
            consume_rule = json.dumps({
                "termsOfUse": terms,
                "maximumDiscountAmount": 15 + (idx - 15) * 2,
                "explanationOfUnmetConditions": f"满{terms}可用",
                "validityPeriod": "24",
            }, ensure_ascii=False)
        elif idx < 40:
            target, goods, ctype = 1, "", 2
            terms = 100 + (idx - 30) * 30
            consume_rule = json.dumps({
                "termsOfUse": terms,
                "discountRate": round(0.05 + (idx - 30) * 0.02, 2),
                "maximumDiscountAmount": 40 + (idx - 30) * 3,
                "explanationOfUnmetConditions": f"满{terms}享折扣",
                "validityPeriod": "24",
            }, ensure_ascii=False)
        else:
            target = 0
            g_num = idx - 40
            goods = f"GOODS_00{g_num + 1}" if g_num < 5 else f"GOODS_UNMATCHED_{g_num}"
            ctype = 1 if g_num % 2 == 0 else 0
            consume_rule = json.dumps({
                "termsOfUse": 50 if ctype == 1 else 0,
                "maximumDiscountAmount": 12 + g_num * 3,
                "explanationOfUnmetConditions": "指定商品可用",
                "validityPeriod": "24",
            }, ensure_ascii=False)

        payload = {
            "name": f"结算压测优惠券_{idx + 1:02d}",
            "source": 0,
            "target": target,
            "goods": goods,
            "type": ctype,
            "validStartTime": start_str,
            "validEndTime": end_str,
            "stock": 1000,
            "receiveRule": json.dumps({"limitPerPerson": 5, "usageInstructions": "结算页试算压测"}, ensure_ascii=False),
            "consumeRule": consume_rule,
        }
        # Avoid @NoDuplicateSubmit collision by ensuring distinct `name` in payload
        resp = post_json(merchant_url, payload)
        if resp.get("code") != "0":
            raise RuntimeError(f"Failed creating template #{idx + 1}: {resp}")
        tid = str(resp["data"])
        created_ids.append(tid)
        # Add to user's ZSet list: member format `{couponTemplateId}_{userCouponId}`
        user_coupon_id = 900000000000000000 + idx + 1
        member = f"{tid}_{user_coupon_id}"
        run_redis("ZADD", zset_key, str(int(now_ts * 1000) + idx), member)

    zcard = run_redis("ZCARD", zset_key)
    print(f"SEED_EXP3_SUCCESS user_id={user_id} zset_key={zset_key} seeded_coupons={zcard}")
    print("SAMPLE_TEMPLATE_IDS=" + ",".join(created_ids[:5]))


if __name__ == "__main__":
    main()
