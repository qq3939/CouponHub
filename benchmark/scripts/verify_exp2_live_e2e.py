import json
import subprocess
import sys
import time
import urllib.request


def post_json(url: str, payload: dict) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def get_json(url: str) -> dict:
    with urllib.request.urlopen(url, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8"))


def run_mysql(sql: str) -> str:
    cmd = ["docker", "exec", "onecoupon-bench-mysql", "mysql", "-uroot", "-proot", "-N", "-B", "-e", sql]
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    if res.returncode != 0:
        raise RuntimeError(f"MySQL error: {res.stderr}")
    return res.stdout.strip()


def main():
    excel_path = sys.argv[1] if len(sys.argv) > 1 else r"benchmark\data\coupon_task_2k.xlsx"
    expected_rows = int(sys.argv[2]) if len(sys.argv) > 2 else 2000
    tag = str(int(time.time()))

    now_ts = time.time()
    start_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(now_ts - 600))
    end_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(now_ts + 24 * 3600))

    # 1. Create template via merchant-admin
    tpl_payload = {
        "name": f"实验二_批量发券实测模板_{tag}",
        "source": 1,
        "target": 1,
        "goods": "",
        "type": 0,
        "validStartTime": start_str,
        "validEndTime": end_str,
        "stock": expected_rows,
        "receiveRule": json.dumps({"limitPerPerson": 1, "usageInstructions": "批量分发测试"}, ensure_ascii=False),
        "consumeRule": json.dumps({
            "termsOfUse": 0,
            "maximumDiscountAmount": 10,
            "explanationOfUnmetConditions": "无门槛立减10元",
            "validityPeriod": "24",
        }, ensure_ascii=False),
    }
    tpl_resp = post_json("http://127.0.0.1:10010/api/merchant-admin/coupon-template/create", tpl_payload)
    print(f"CREATE_TEMPLATE_RESP={json.dumps(tpl_resp, ensure_ascii=False)}")
    if tpl_resp.get("code") != "0":
        raise RuntimeError(f"Template creation failed: {tpl_resp}")
    tpl_id = str(tpl_resp["data"])

    # 2. Create immediate distribution task via merchant-admin (triggers RowCountListener + RocketMQ -> distribution)
    task_payload = {
        "taskName": f"实验二_EasyExcel批量推送_{tag}",
        "fileAddress": excel_path,
        "notifyType": "",
        "couponTemplateId": tpl_id,
        "sendType": 0,
    }
    t0 = time.time()
    task_resp = post_json("http://127.0.0.1:10010/api/merchant-admin/coupon-task/create", task_payload)
    api_elapsed_ms = (time.time() - t0) * 1000.0
    print(f"CREATE_TASK_RESP={json.dumps(task_resp, ensure_ascii=False)} api_elapsed_ms={api_elapsed_ms:.2f}")
    if task_resp.get("code") != "0":
        raise RuntimeError(f"Task creation failed: {task_resp}")

    # 3. Poll t_coupon_task in MySQL until status == 3 (SUCCESS) or timeout
    task_row = ""
    for sec in range(90):
        task_row = run_mysql(
            f"SELECT id, batch_id, send_num, status, COALESCE(completion_time, 'NULL'), COALESCE(fail_file_address, 'NULL') "
            f"FROM one_coupon_0.t_coupon_task WHERE coupon_template_id = {tpl_id} ORDER BY id DESC LIMIT 1;"
        )
        if task_row:
            cols = task_row.split("\t")
            status = int(cols[3])
            send_num = cols[2]
            if sec % 5 == 0 or status in (2, 3):
                print(f"POLL t={sec}s task_id={cols[0]} send_num={send_num} status={status} completion={cols[4]}")
            if status in (2, 3) and send_num != "NULL":
                break
        time.sleep(1)

    total_e2e_sec = time.time() - t0
    union_parts = [
        f"SELECT user_id FROM one_coupon_0.t_user_coupon_{i} WHERE coupon_template_id = {tpl_id}" for i in range(16)
    ] + [
        f"SELECT user_id FROM one_coupon_1.t_user_coupon_{i} WHERE coupon_template_id = {tpl_id}" for i in range(16, 32)
    ]
    issued = run_mysql(f"SELECT COUNT(*), COUNT(DISTINCT user_id) FROM ({' UNION ALL '.join(union_parts)}) u;")
    print(f"E2E_TASK_ROW={task_row}")
    print(f"E2E_ISSUED_DB={issued}")
    print(f"E2E_ELAPSED_SEC={total_e2e_sec:.2f}")


if __name__ == "__main__":
    main()
