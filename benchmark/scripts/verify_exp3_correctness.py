import json
import sys
import urllib.request


def post_json(url: str, payload: dict, user_id: str) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=data,
        headers={"Content-Type": "application/json", "X-User-Id": user_id},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8"))


def normalize(resp: dict):
    data = resp.get("data") or {}
    avail = [
        (c.get("id"), str(c.get("couponAmount")))
        for c in (data.get("availableCouponList") or [])
    ]
    unavail = sorted([c.get("id") for c in (data.get("notAvailableCouponList") or [])])
    return avail, unavail


def main():
    body_path = sys.argv[1]
    user_id = sys.argv[2] if len(sys.argv) > 2 else "1810518709471555585"
    with open(body_path, "r", encoding="utf-8") as f:
        payload = json.load(f)

    r_base = post_json("http://127.0.0.1:10030/api/benchmark/settlement/coupon-query-baseline", payload, user_id)
    r_opt = post_json("http://127.0.0.1:10030/api/settlement/coupon-query", payload, user_id)

    avail_base, unavail_base = normalize(r_base)
    avail_opt, unavail_opt = normalize(r_opt)

    print("=== EXPERIMENT 3 FUNCTIONAL EQUIVALENCE CHECK ===")
    print(f"BASELINE: code={r_base.get('code')} available={len(avail_base)} notAvailable={len(unavail_base)}")
    print(f"OPTIMIZED: code={r_opt.get('code')} available={len(avail_opt)} notAvailable={len(unavail_opt)}")
    print(f"TOP5_AVAILABLE_BASELINE={avail_base[:5]}")
    print(f"TOP5_AVAILABLE_OPTIMIZED={avail_opt[:5]}")

    # Check same multiset of (id, amount) and non-increasing sort order of amounts
    amounts_base = [float(a) for _, a in avail_base]
    amounts_opt = [float(a) for _, a in avail_opt]
    same_avail_set = sorted(avail_base) == sorted(avail_opt)
    same_unavail_set = unavail_base == unavail_opt
    sorted_desc = amounts_base == sorted(amounts_base, reverse=True) and amounts_opt == sorted(amounts_opt, reverse=True)
    ok = (r_base.get("code") == "0" and r_opt.get("code") == "0" and same_avail_set and same_unavail_set and sorted_desc)
    print(f"EQUIVALENCE_VERDICT={'PASS' if ok else 'FAIL'}")
    if not ok:
        sys.exit(1)


if __name__ == "__main__":
    main()
