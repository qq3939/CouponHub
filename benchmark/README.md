# CouponHub 分布式优惠券营销系统 — 本地真实性能与并发压测报告

> **实测声明**：本报告所有数据均采集自本机真实运行的 Spring Boot 微服务集群（`merchant-admin` / `engine` / `settlement` / `distribution`）与隔离容器化真实中间件（MySQL 8.4.13、Redis 7.4.11、RocketMQ 5.3.2），**零 Mock、零估算、零核心业务源码侵入**。报告中每一项量化指标均可逐一追溯至 [`raw_logs/`](./raw_logs) 下的原始日志与 CSV 数据。

---

## 一、测试环境与数据基线

### 1.1 软硬件与中间件版本（回溯日志：[`raw_logs/env_baseline.txt`](./raw_logs/env_baseline.txt)）

| 维度 | 实测环境配置 |
| :--- | :--- |
| **操作系统** | Microsoft Windows 11 (`10.0.26200`) |
| **CPU / 内存** | Intel(R) Core(TM) Ultra 5 125H（14 核 18 逻辑线程） / 16 GB RAM |
| **JDK / 构建工具** | Amazon Corretto OpenJDK `17.0.18+9-LTS` / Apache Maven `3.9.11` / Python `3.13.9` |
| **应用架构** | Spring Boot `3.0.7` + MyBatis-Plus `3.5.7` + ShardingSphere `5.3.2` + Redisson `3.27.2` + EasyExcel `4.0.1` + RocketMQ Starter `2.3.0` |
| **MySQL（隔离容器）** | MySQL `8.4.13`（`127.0.0.1:3307`，`innodb-buffer-pool-size=256M`，`max-connections=500`；导入完整分片 Schema：2 库 16 张模板分表、2 库 32 张用户领券分表） |
| **Redis（隔离容器）** | Redis `7.4.11`（`127.0.0.1:6379`，`maxmemory=512mb`，`appendonly=no`） |
| **RocketMQ（隔离容器）** | Apache RocketMQ `5.3.2`（`127.0.0.1:9876 / 10911`，`namesrv` 堆 `-Xms192m -Xmx192m`，`broker` 堆 `-Xms384m -Xmx384m`，开启 `autoCreateTopicEnable=true` 与 `timerWheelEnable=true` 5.x 任意延时消息） |
| **已验证在线服务** | `merchant-admin (10010)`、`engine (10020)`、`settlement (10030)`、`distribution (10040)`（连通性日志：[`raw_logs/connectivity_check.log`](./raw_logs/connectivity_check.log)） |

### 1.2 压测工具与预置数据基线

- **HTTP 压测客户端**：基于 JDK 17 `java.net.http.HttpClient`（HTTP/1.1 Keep-Alive）自研高精度压测客户端 [`LoadTestClient.java`](./harness/client/com/nageoffer/onecoupon/benchmark/client/LoadTestClient.java)，显式配置 `-Djdk.httpclient.connectionPoolSize=1024 -Djdk.httpclient.keepalive.timeout=60`，采用 `CountDownLatch` 严格对齐所有并发线程瞬时起跑，并在每次正式采样前对独立预热数据执行 Warm-up。
- **服务端统一运行参数**（对照组与实验组运行于同一 `engine`/`settlement` 进程、同一套中间件）：
  - `engine (10020)`：`-Xms512m -Xmx1024m`，Tomcat `threads.max=200`、`accept-count=1000`，ShardingSphere + HikariCP `maximum-pool-size=30`（调优后关闭 `GlobalExceptionHandler` 同步堆栈日志及 SQL StdOut）。
  - `settlement (10030)`：`-Xms256m -Xmx512m`，通过启动参数 `--framework.cache.redis.prefix=` 注入空前缀，不修改主业务源码。
- **三组实验预置数据量**：
  - **实验一（抢券）**：通过真实 `merchant-admin` 创建 4 张优惠券模板——主场景每张预置 **100 张库存、每人限领 1 张**，发起 **500 并发线程 / 5,000 次请求**（含 **3,000 个独立用户 + 2,000 次针对前 100 个账号的重复恶意请求**，预热 400 次 @ 200 线程）；补充高写争用场景每张预置 **1,000 张库存**，发起 **500 并发线程 / 1,000 次请求**（800 独立用户 + 200 重复恶意请求）。
  - **实验二（Excel 解析）**：使用 EasyExcel 生成 **100,000 行**（`data/coupon_task_100k.xlsx`，1.94 MB）与 **200,000 行**（`data/coupon_task_200k.xlsx`，3.88 MB）标准三列用户清单（用户ID、手机号、邮箱）；统一使用相同 JVM 参数 `-Xms256m -Xmx512m -XX:+UseG1GC` 启动独立进程对比，并外挂 `-Xlog:gc*,gc+heap=info` 与 `jstat -gc -t <pid> 200`。另生成 2,000 行文件 `coupon_task_2k.xlsx` 验证 `merchant-admin → RocketMQ → distribution → MySQL` 真实微服务全链路。
  - **实验三（结算查券与试算）**：通过真实 `merchant-admin` 创建 **50 张混合类型优惠券**（15 张无门槛立减 + 15 张满减 + 10 张折扣 + 10 张指定商品券，其中针对测试订单 300 元精确匹配 **36 张可用 / 14 张不可用**）并写入测试用户 Redis ZSet；预热 30 次后连续顺序请求 **100 次**采样（同时补充 20 并发 × 500 请求压测），并用 Redis `INFO stats` / `INFO commandstats` 实测服务端 RTT / I/O 系统调用次数。

---

## 二、三组实验量化对比表

### 实验一：高并发抢券压测（`engine:10020`）

#### 1A. 主场景：100 库存瞬时秒杀混合负载（500 并发线程，5,000 请求，含 2,000 次重复用户恶意请求）

| 指标 | 优化前对照组<br>（直接查库 + MySQL 条件扣减） | 中间态参考<br>（Redis Lua + 同步写库 `/redeem`） | 最终优化方案<br>（Redis Lua + RocketMQ 异步 `/redeem-mq`） | 优化后 vs 优化前<br>提升幅度 | 原始日志溯源 |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **综合 QPS** | 1,027.72 | 1,389.68 | **1,338.77** | **+30.3%** | `exp1_baseline_summary.log`<br>`exp1_sync_lua_summary.log`<br>`exp1_optimized_mq_summary.log` |
| **全局平均耗时 (Avg)** | 461.83 ms | 328.44 ms | **318.90 ms** | **-30.9%** | 同上 |
| **全局 P95 耗时** | 1,901.47 ms | 414.19 ms | **514.99 ms** | **-72.9% (3.69x)** | 同上 |
| **全局 P99 耗时** | 2,115.91 ms | 2,090.79 ms | **564.60 ms** | **-73.3% (3.75x)** | 同上 |
| **全局最大耗时 (Max)** | 2,433.80 ms | 3,481.26 ms | **614.74 ms** | **-74.7% (3.96x)** | 同上 |
| **成功抢券写链路 Avg（100 笔）** | 1,092.93 ms | 2,078.59 ms | **143.41 ms** | **-86.9% (7.62x)** | `exp1_latency_breakdown.log`<br>`exp1_*_latencies.csv` |
| **成功抢券写链路 P99（100 笔）** | 1,750.27 ms | 3,470.73 ms | **221.19 ms** | **-87.4% (7.91x)** | 同上 |
| **HTTP 错误率** | 0.00% | 0.00% | **0.00%** | 持平（0 失败） | `exp1_*_summary.log` |
| **数据库最终发券数 / 重复数** | 100 / 0 | 100 / 0 | **100 / 0** | **0 超卖 / 0 重复** | `exp1_verify_db_*.log` |

> **关键现象解读**：在 100 库存 / 5,000 请求中，98%（4,900 次）请求落入售罄分支。对照组售罄后仅触发单条主键走缓冲池的 `SELECT` 即返回，因此全局混合 QPS 被售罄读拉高至 1,027；但**真正发生库存扣减写争用的 100 笔成功请求**以及全量长尾延迟差异悬殊：`redeem-mq` 将全局 P99 从 **2,115.91 ms 降至 564.60 ms（-73.3%）**，将成功抢券写链路平均耗时从 **1,092.93 ms 压降至 143.41 ms（-86.9%，7.62 倍提速）**；而中间态同步写库 `/redeem` 虽靠 Lua 挡住了售罄请求（P95=414 ms），但 100 笔胜出请求仍在 Tomcat 线程内同步争抢 MySQL 单行锁并发送延时 MQ，导致其 P99 仍高达 **2,090.79 ms**，充分证明了 **RocketMQ 异步落库削峰** 对消除长尾抖动的决定性价值。

#### 1B. 补充场景：高写争用极限压测（1,000 库存，500 并发线程，1,000 请求 = 800 独立用户 + 200 重复恶意请求）

为剔除“98% 售罄快速返回”对写入吞吐的稀释，额外测试持续库存写争用场景（800 笔真实扣减并发打满）：

| 指标 | 优化前对照组（DB 直扣） | 最终优化方案（`/redeem-mq`） | 提升幅度 | 原始日志溯源 |
| :--- | :---: | :---: | :---: | :--- |
| **持续写争用 QPS** | 76.78 | **282.37** | **+267.8% (3.68x)** | `exp1_hotwrite_baseline_summary.log`<br>`exp1_hotwrite_optimized_summary.log` |
| **平均耗时 (Avg)** | 5,255.95 ms | **1,437.36 ms** | **-72.7%** | 同上 |
| **P50 耗时** | 5,404.33 ms | **439.35 ms** | **-91.9% (12.3x)** | 同上 |
| **P95 / P99 耗时** | 7,542.46 / 8,152.24 ms | **2,733.04 / 2,765.27 ms** | **-63.8% / -66.1%** | 同上 |
| **重复恶意请求拦截层级** | MySQL 查库 177 + 唯一索引冲突 23 | **Redis Lua 前置拦截 200（0 穿透 DB）** | 数据库写冲击 **-100%** | `exp1_hotwrite_verify_*.log` |

---

### 实验二：批量发券大文件 Excel 解析内存对比（统一限制 `-Xms256m -Xmx512m -XX:+UseG1GC`）

| 测试规模 | 指标 | 优化前对照组<br>（Apache POI `XSSFWorkbook` 全量 DOM） | 流式对象方案<br>（`EasyExcel` 流式解析 `CouponTaskExcelObject`） | 轻量计数监听器<br>（`EasyExcel` + `RowCountListener`） | 流式对象 vs POI<br>改善幅度 | 原始日志溯源 |
| :---: | :--- | :---: | :---: | :---: | :---: | :--- |
| **10 万行**<br>(`1.94 MB`) | **采样堆内存峰值** | 405.26 MB（Committed 扩至 512 MB） | **134.90 MB**（Committed 恒定 256 MB） | 119.62 MB | **-66.7%** | `exp2_100k_summary.log`<br>`exp2_100k_*_stdout.log` |
| **10 万行** | **G1 老年代峰值 (`jstat OU`)** | 380.26 MB（`389,391 KB`） | **18.90 MB**（`19,356.5 KB`） | 19.32 MB | **-95.0% (20.1x 节省)** | `exp2_100k_*_jstat.log`<br>`exp2_100k_*_gc.log` |
| **10 万行** | **GC 次数（Young / Full）** | 21 / 0（+10 次并发标记） | **5 / 0** | 4 / 0 | **GC 次数 -76.2%** | 同上 |
| **10 万行** | **GC 总耗时 (STW)** | 265 ms（jstat `GCT=276 ms`） | **16 ms**（jstat `GCT=17 ms`） | 13 ms | **GC 耗时 -94.0%** | 同上 |
| **10 万行** | **解析总耗时 / 是否 OOM** | 3,498 ms / 否（逼近 512 MB 极限） | **1,793 ms / 否** | 1,630 ms / 否 | **耗时 -48.7% (1.95x)** | `exp2_100k_summary.log` |
| **20 万行**<br>(`3.88 MB`) | **采样堆峰值 / 老年代峰值** | 510.82 MB / **511.82 MB** | **134.17 MB / 19.41 MB** | 157.91 MB / 19.49 MB | **老年代仅 +0.51 MB（实证 `O(1)` 空间）** | `exp2_200k_summary.log`<br>`exp2_200k_*_jstat.log` |
| **20 万行** | **GC 次数 / STW 耗时** | **127 次（91 Young + 36 Full）/ 3,187 ms** | **6 次（6 Young + 0 Full）/ 18 ms** | 5 次 / 16 ms | **Full GC 36→0，GC 耗时 -99.4%** | `exp2_200k_*_gc.log` |
| **20 万行** | **解析总耗时 / 是否 OOM** | 6,488 ms 后 **触发 `OutOfMemoryError`（解析 0 行）** | **2,000 ms / 否（完整解析 200,000 行）** | 1,806 ms / 否 | **彻底根除大文件 OOM** | `exp2_200k_poi_stdout.log`<br>`exp2_200k_easyexcel_stdout.log` |

> **微服务真实全链路实测（[`raw_logs/exp2_live_e2e_distribution.log`](./raw_logs/exp2_live_e2e_distribution.log)）**：在运行的 `merchant-admin (10010)` 与 `distribution (10040)` 上提交 `coupon_task_2k.xlsx`（2,000 行），创建任务接口同步返回耗时仅 **95.90 ms**，异步线程池 `RowCountListener` 在 1 秒内回填 `send_num=2000`，经 RocketMQ 由 `CouponTaskExecuteConsumer` → `ReadExcelDistributionListener` 流式解析并批量落库，全链路 **14.80 s** 完成，任务状态变为 `3 (SUCCESS)`，全库 32 张分表实落 **2,000** 条领券记录（2,000 独立用户，0 失败）。

---

### 实验三：结算页多券查询与试算耗时对比（`settlement:10030`，50 张混合优惠券）

#### 3A. 主场景：连续请求 100 次（预热 30 次后采样，`concurrency=1`）

| 指标 | 优化前对照组<br>（循环单次 `HGETALL` + 串行算价） | 最终优化方案<br>（`Redis Pipeline` + `CompletableFuture` 并行算价） | 提升幅度 | 原始日志溯源 |
| :--- | :---: | :---: | :---: | :--- |
| **单次请求网络 RTT 次数** | **51 次**（1 `ZRANGE` + 50 `HGETALL`） | **2 次**（1 `ZRANGE` + 1 Pipeline 批次） | **-96.1% (25.5x 减少)** | `exp3_baseline_seq100_redis_stats.log`<br>`exp3_optimized_seq100_redis_stats.log` |
| **Redis 100 次总读/写系统调用** | `reads=5,151` / `writes=5,148` | **`reads=206` / `writes=204`** | **-96.0%** | 同上（Redis `INFO stats` 实测） |
| **Redis 单次 `HGETALL` 均耗** | 7.32 µs | **1.97 µs** | **-73.1%** | 同上（Redis `INFO commandstats`） |
| **平均响应耗时 (Avg)** | 55.00 ms (`54.995 ms`) | **11.56 ms** (`11.561 ms`) | **-79.0% (4.76x 提速)** | `exp3_baseline_seq100_summary.log`<br>`exp3_optimized_seq100_summary.log` |
| **P50 / P95 耗时** | 50.26 ms / 99.73 ms | **9.38 ms / 20.57 ms** | **-81.3% / -79.4%** | 同上 |
| **P99 耗时** | 127.98 ms (`127.975 ms`) | **34.02 ms** (`34.022 ms`) | **-73.4% (3.76x 提速)** | 同上 |
| **单线程连续吞吐 (QPS)** | 18.10 | **84.45** | **+366.6% (4.67x)** | 同上 |

#### 3B. 补充场景：20 并发线程 × 500 请求（预热 50 次）

| 指标 | 优化前对照组 | 最终优化方案 | 提升幅度 | 原始日志溯源 |
| :--- | :---: | :---: | :---: | :--- |
| **并发 QPS** | 207.50 | **667.98** | **+221.9% (3.22x)** | `exp3_baseline_c20_summary.log`<br>`exp3_optimized_c20_summary.log` |
| **平均耗时 (Avg) / P99** | 94.05 ms / 145.81 ms | **28.49 ms / 101.12 ms** | **-69.7% / -30.6%** | 同上 |

---

## 三、数据一致性与正确性校验记录

### 3.1 实验一（`redeem-mq` 100 库存抢券）：MySQL 全库 32 分表真实 SQL 校验

压测结束并等待 RocketMQ 异步消费完成后，执行跨 2 库 16 模板表与 2 库 32 用户券表（`t_user_coupon_0..31`）聚合核验（摘自 [`raw_logs/exp1_verify_db_optimized_mq.log`](./raw_logs/exp1_verify_db_optimized_mq.log)）：

```text
=== EXPERIMENT 1 DB & REDIS CONSISTENCY CHECK ===
COUPON_TEMPLATE_ID=2123747746673901570
EXPECTED_ISSUED=100
--- 1. Template Row Across All 16 Shards ---
table	id	shop_number	name	remaining_stock	status
one_coupon_1.t_coupon_template_15	2123747746673901570	1810714735922956666	实验一_实验组LuaMQ_100库存_1795175894	0	0
--- 2. Issued User Coupons Across All 32 Shards ---
TOTAL_ISSUED_ROWS=100
DISTINCT_USERS=100
DUPLICATE_USER_GROUPS=0
--- 3. Redis Cache Stock ---
REDIS_STOCK=0
--- 4. Non-Empty User Coupon Shards Distribution (节选) ---
one_coupon_0.t_user_coupon_0	5
one_coupon_0.t_user_coupon_6	10
one_coupon_1.t_user_coupon_24	11
one_coupon_1.t_user_coupon_30	8
CONSISTENCY_VERDICT=PASS (0 oversell, 0 duplicate)
```

> **结论**：模板表 `remaining_stock=0`、Redis 缓存 `stock=0`、全库 32 张分表总发券行数严格等于 **100**、去重用户数严格等于 **100**、重复领券用户组数为 **0**；对照组（`exp1_verify_db_baseline.log`）与中间态（`exp1_verify_db_sync_lua.log`）同样严格通过 `100 / 100 / 0` 校验；补充高写争用 1,000 库存场景中 800 独立用户精确落盘 800 行（32 分表每表均匀分布精确 25 行），剩余库存 `200`（`800 + 200 = 1000`）。

### 3.2 实验一：RocketMQ 真实异步消费日志片段（摘自 [`raw_logs/exp1_tuned_mq_consumer_sample.log`](./raw_logs/exp1_tuned_mq_consumer_sample.log)）

```text
2026-11-20T19:59:00.644+08:00  INFO 33752 --- [on-redeem_cg_11] UserCouponRedeemConsumer : [消费者] 用户兑换优惠券 - 执行消费逻辑，消息体：{"keys":"e38c1699-1c8c-4ed0-9232-fa2bf47da0b6","message":{"couponTemplate":{"id":"2123747746673901570",...,"stock":100},"receiveCount":1,"requestParam":{"couponTemplateId":"2123747746673901570","shopNumber":"1810714735922956666","source":0},"userId":"3300000000000002848"},...}
2026-11-20T19:59:00.656+08:00  INFO 33752 --- [on-redeem_cg_15] UserCouponRedeemConsumer : [消费者] 用户兑换优惠券 - 执行消费逻辑，消息体：{"keys":"0c8b2b06-02e5-4c66-9d8c-e7f3e3127e4f","message":{...,"userId":"3300000000000000016"},...}
2026-11-20T19:58:35.877+08:00  INFO 33752 --- [-10020-exec-117] CommonSendProduceTemplate : [生产者] 延迟关闭用户已领取优惠券 - 发送结果：SEND_OK，消息ID：0AF032C283D86D06D69C66222D540000，消息Keys：2123747834640990210
```

### 3.3 实验二（20 万行 OOM 实证）与实验三（结果等价性）原始证据摘录

- **实验二 20 万行 `jstat -gc` 与 OOM 证据**（摘自 [`raw_logs/exp2_200k_poi_jstat.log`](./raw_logs/exp2_200k_poi_jstat.log) 与 [`raw_logs/exp2_200k_poi_stdout.log`](./raw_logs/exp2_200k_poi_stdout.log)）：
  ```text
  # Apache POI XSSFWorkbook (-Xms256m -Xmx512m): OU 飙升至 524,099 KB (511.82 MB), FGC=36 次, FGCT=2.783s
  Timestamp ... OC        OU         YGC   YGCT   FGC  FGCT   GCT
  6.2       ... 524288.0  524099.2   88    0.404  30   2.135  2.553
  6.9       ... 522240.0  522184.1   91    0.406  36   2.783  3.203
  OOM_TRIGGERED=true | ERROR=java.lang.OutOfMemoryError: Java heap space | PARSED_ROWS=0

  # EasyExcel 流式解析 (-Xms256m -Xmx512m): OU 恒定 19,880 KB (19.41 MB), FGC=0 次, GCT=0.019s
  2.4       ... 97280.0   19880.0    6     0.019  0    0.000  0.019
  OOM_TRIGGERED=false | ERROR=NONE | PARSED_ROWS=200000 | ELAPSED_MS=2000
  ```
- **实验三功能等价性校验**（摘自 [`raw_logs/exp3_equivalence_check.log`](./raw_logs/exp3_equivalence_check.log)）：
  ```text
  BASELINE:  code=0 available=36 notAvailable=14
  OPTIMIZED: code=0 available=36 notAvailable=14
  TOP5_AVAILABLE_BASELINE =[('2123749422503870465', '51.0'), ('2123749421887307778', '45.0'), ('2123749421182664706', '39.0'), ('2123749420473827329', '33.0'), ('2123749412613701633', '31')]
  TOP5_AVAILABLE_OPTIMIZED=[('2123749422503870465', '51.0'), ('2123749421887307778', '45.0'), ('2123749421182664706', '39.0'), ('2123749420473827329', '33.0'), ('2123749412613701633', '31')]
  EQUIVALENCE_VERDICT=PASS
  ```

---

## 四、实测踩坑与调优记录（真实排障全过程）

本次全链路真实环境搭建与压测过程中，实际定位并解决了 7 个典型工程问题：

1. **【严重性能瓶颈】`GlobalExceptionHandler` 同步堆栈日志引发标准输出锁争用（实验一 Run 1 → Run 2 调优）**
   - **现象**：实验一首次压测（Run 1，500 并发 × 2,000 请求，见 `exp1_run1_untuned_*.log`）时，`redeem-mq` 仅跑到 **472.87 QPS**、P99 高达 **1,313.47 ms**，仅比 DB 基线（311.08 QPS）快 52%，严重低于预期。
   - **根因定位**：排查发现首轮压测期间 `service_engine.log` 在 17 秒内暴涨至 **9.47 MB（40,985 行）**。所有业务拒单（售罄与限领）均通过抛出 `ServiceException` 触发 `@ExceptionHandler`，同步构造异常栈、调 `getStackTrace()` 拼装堆栈并执行 `log.error(...)` 打到控制台；高并发下在 Logback `ConsoleAppender`（`OutputStreamAppender` `ReentrantLock` 写锁）与标准输出管道背压上引发严重竞争。
   - **调优与复测**：在启动参数中关闭 `GlobalExceptionHandler` 同步错误刷屏，将服务输出改为直接文件重定向消除管道背压，同时将外层 `spring.datasource.hikari.maximum-pool-size` 显式对齐至 `30`。调优并将样本扩大至 5,000 请求后，`redeem-mq` 综合观测总吞吐升至 **1,338.77 QPS**（+183.1%），P99 从 1,313 ms 降至 **564.60 ms**。
   - **工程改进建议**：预期内的秒杀售罄/限领拒单不应走同步 `ERROR` 堆栈日志，应降级为指标计数器（Micrometer Counter）或异步 Logback `AsyncAppender`，并直接返回业务状态码避免频繁构建异常堆栈（`fillInStackTrace`）。

2. **【源码级缺陷】抢券 Lua 脚本 `EXPIRE` 误传毫秒时间戳导致 Redis Key 过期时间长达 5.6 万年**
   - **现象**：压测后抽检用户限领 Key（见 `raw_logs/exp1_verify_db_optimized_mq.log` 末尾），实测 `TTL_SECONDS = 1795262293983`（约 **56,927 年**，而非预期的 24 小时）。
   - **根因**：Java 侧向 Lua 传入 `validEndTime.getTime()`（13 位毫秒级 Unix 时间戳），但 Lua 脚本调用的是相对秒数指令 `redis.call('EXPIRE', KEYS[2], ARGV[1])` 而非 `PEXPIREAT`。
   - **修复方案**：将 Lua 中的过期设置改为 `redis.call('PEXPIREAT', KEYS[2], ARGV[1])`（或在 Java 侧折算为剩余秒数传入），防止大促后海量用户限领 Key 长期驻留 Redis 引发内存泄漏。

3. **【配置与序列化陷阱】`settlement` 模块底层 Pipeline 拼接 `null` 前缀**
   - **现象**：在 `executePipelined` 底层连接中调用 `connection.hashCommands().hGetAll(...)` 会绕过 `RedisKeySerializer`，代码手动拼接 `redisDistributedProperties.getPrefix() + key`。但配置未显式声明 `prefix` 时默认值为 `null`，拼出 `"nullone-coupon_engine:template:..."` 导致查不到任何缓存。
   - **解决**：压测启动时通过命令行参数 `--framework.cache.redis.prefix=` 无侵入注入空串；源码侧应使用 `Optional.ofNullable(...).orElse("")` 做空值保护。

4. **【事务边界缺陷】`distribution` 消费者写出失败清单未自动创建 `tmp/` 目录引发事务回滚**
   - **现象**：首次执行 `merchant-admin → distribution` 2,000 行真实分发 E2E 时，消费者在 0 条失败记录下仍尝试写出 `tmp/用户分发记录失败Excel-xxx.xlsx`，因父目录不存在抛出 `FileNotFoundException`，导致外层 `@Transactional` 整批回滚并触发 RocketMQ 反复重试。
   - **解决**：工作目录预建 `tmp/`（并在文件写出前补齐 `mkdirs()` 防御），重测 14.80 秒一次性完成 2,000 条全量分发且任务状态正常流转为 `SUCCESS`。

5. **【中间件初始化兼容】初始化 SQL 跨行 `USE` 语句导致 MySQL 8.4 CLI 报错**
   - **现象**：MySQL 8.4 容器自动导入初始 SQL 时报错 `ERROR at line 6: USE must be followed by a database name`——原 SQL 将 `USE` 与库名拆成两行，而 MySQL CLI 将 `USE` 作为单行客户端指令解析。
   - **解决**：在 [`config/init-onecoupon.sql`](./config/init-onecoupon.sql) 中规范化为单行 `USE one_coupon_0;`，成功初始化 2 库全部分片表。

6. **【跨平台编译编码】Windows 默认 GBK 导致中文表头注解乱码风险**
   - **现象**：未显式声明 `project.build.sourceEncoding` 时，Windows 环境默认按 GBK 编译可能破坏 `@ExcelProperty("用户ID")` 中文列名映射。
   - **解决**：构建与编译统一指定 `-encoding UTF-8` / `-Dproject.build.sourceEncoding=UTF-8`。

7. **【RocketMQ 5.x 延时上限与多用户压测注入】**
   - RocketMQ 5.x 定时轮默认 `timerMaxDelaySec = 72h`，压测模板有效期统一设置为 `+24h`、`validityPeriod=24`，确保 `syncSendDeliverTimeMills` 100% 返回 `SEND_OK`。
   - 通过 [`BenchmarkEngineConfig.java`](./harness/engine/com/nageoffer/onecoupon/engine/benchmark/BenchmarkEngineConfig.java) 挂载高优先级拦截器（`order=100`）解析 `X-User-Id` 请求头，在不侵入业务模块的前提下实现 3,000+ 真实独立用户并发压测。

---

## 五、核心链路模块索引

### 链路一：高并发抢券（`engine` 模块 + `framework` 幂等切面）

| 层级 | 模块与核心组件 | 关键工程机制说明 |
| :--- | :--- | :--- |
| **入口层** | `engine` — `UserCouponController` | 提供同步落库对照接口 `/redeem` 与异步削峰优化接口 `/redeem-mq`，结合 `BenchmarkBaselineRedeemController` 构成三阶段完整对照 |
| **模板缓存层** | `engine` — `CouponTemplateServiceImpl` | Redis Hash 缓存 → Redisson 布隆过滤器 → 空值缓存（30min）→ Redisson 分布式锁双重判定（DCL）→ Lua `HMSET+EXPIREAT` 原子回种 |
| **原子预扣层** | `engine` — `stock_decrement_and_save_user_receive.lua` | 单 Lua 原子完成库存校验、每人限领校验、计数自增与库存扣减，并用 14-bit 位移单 `Long` 返回“状态码 + 领取次数” |
| **消息生产层** | `engine` — `AbstractCommonSendProduceTemplate` | 模板方法模式统一封装普通消息 `syncSend` 与 RocketMQ 5.x 任意延时消息 `syncSendDeliverTimeMills` |
| **消费幂等与落库** | `framework` — `NoMQDuplicateConsumeAspect`<br>`engine` — `UserCouponRedeemConsumer` | `@NoMQDuplicateConsume` 基于 Redis Lua `SET NX GET PX` 实现“消费中/已完成”双态幂等；事务内执行条件扣减 `WHERE stock >= 1` + 联合唯一索引 `(user_id, coupon_template_id, receive_count)` 双重防超卖/防重 |

### 链路二：商家批量发券大文件流式解析（`merchant-admin` + `distribution`）

| 层级 | 模块与核心组件 | 关键工程机制说明 |
| :--- | :--- | :--- |
| **任务创建与防重** | `merchant-admin` — `CouponTaskController` / `CouponTaskServiceImpl` | `@NoDuplicateSubmit` 分布式锁防抖；创建接口 95ms 快速返回，自定义线程池异步 `RowCountListener` 流式统计行数 + Redisson `RDelayedQueue`（20s）宕机兜底补偿 |
| **流式解析与续传** | `distribution` — `ReadExcelDistributionListener` | EasyExcel SAX 逐行解析实现 `O(1)` 堆内存开销；Redis 记录 `rowCount` 进度支持宕机断点续传；Lua 预扣并每攒满 `5,000` 条聚合投递 1 条批量落库 MQ |
| **批量落库与容错** | `distribution` — `CouponExecuteDistributionConsumer` | MyBatis-Plus 批量插入；遇到 `BatchExecutorException` 自动降级逐条插入定位冲突记录并回补库存，最后用 EasyExcel 导出失败明细表 |

### 链路三：结算页多券查询与并行试算（`settlement` 模块）

| 层级 | 模块与核心组件 | 关键工程机制说明 |
| :--- | :--- | :--- |
| **查询与编排** | `settlement` — `CouponQueryServiceImpl` | `ZRANGE` 取用户券列表（1 RTT）→ `executePipelined` 合并 N 次 `HGETALL` 为 1 次网络往返（总计 2 RTT）→ `partitioningBy` 拆分全店券/单品券 → CPU 密集型线程池（`SynchronousQueue` + `CallerRunsPolicy`）+ `CompletableFuture.allOf` 并行试算并按优惠额降序排列 |
| **算价策略** | `settlement` — `CouponCalculationService` / `CouponFactory` | 策略模式 + 简单工厂封装立减、满减、折扣封顶三类试算规则 |
