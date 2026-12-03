import json
import sys
import time
import urllib.request


def post_json(url: str, payload: dict) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8"))


def create_template(name: str, stock: int, limit_per_person: int) -> str:
    now_ts = time.time()
    start_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(now_ts - 600))
    # 24h validity stays safely within RocketMQ 5.x default timerMaxDelaySec (72h)
    end_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(now_ts + 24 * 3600))
    payload = {
        "name": name,
        "source": 0,
        "target": 1,
        "goods": "",
        "type": 1,
        "validStartTime": start_str,
        "validEndTime": end_str,
        "stock": stock,
        "receiveRule": json.dumps({"limitPerPerson": limit_per_person, "usageInstructions": "高并发抢券实测"}, ensure_ascii=False),
        "consumeRule": json.dumps({
            "termsOfUse": 100,
            "maximumDiscountAmount": 20,
            "explanationOfUnmetConditions": "满100减20",
            "validityPeriod": "24",
        }, ensure_ascii=False),
    }
    resp = post_json("http://127.0.0.1:10010/api/merchant-admin/coupon-template/create", payload)
    print(f"CREATE [{name}] stock={stock} limit={limit_per_person} -> {json.dumps(resp, ensure_ascii=False)}")
    if resp.get("code") != "0":
        raise RuntimeError(f"Failed to create template {name}: {resp}")
    return str(resp["data"])


def main():
    tag = sys.argv[1] if len(sys.argv) > 1 else str(int(time.time()))
    result = {
        "shopNumber": "1810714735922956666",
        "warmup_template_id": create_template(f"压测预热券_{tag}", 10000, 10),
        "baseline_template_id": create_template(f"实验一_对照组DB直扣_100库存_{tag}", 100, 1),
        "optimized_template_id": create_template(f"实验一_实验组LuaMQ_100库存_{tag}", 100, 1),
        "sync_lua_template_id": create_template(f"实验一_中间态Lua同步DB_100库存_{tag}", 100, 1),
    }
    out_path = "benchmark/config/exp1_templates.json"
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(result, f, indent=2, ensure_ascii=False)
    print("SAVED_TEMPLATES=" + json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
