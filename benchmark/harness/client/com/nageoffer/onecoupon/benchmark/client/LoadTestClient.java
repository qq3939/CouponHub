package com.nageoffer.onecoupon.benchmark.client;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JDK 17 高并发 HTTP 压测客户端（支持预热 Warm-up、CountDownLatch 瞬时对齐起跑、多用户 + 重复用户恶意请求混合、完整 QPS/Avg/P50/P90/P95/P99 统计及逐请求 CSV 落盘）。
 */
public class LoadTestClient {

    public static void main(String[] args) throws Exception {
        Map<String, String> params = parseArgs(args);
        String mode = params.getOrDefault("mode", "redeem"); // redeem | settlement
        String url = params.get("url");
        String warmupUrl = params.getOrDefault("warmup-url", url);
        String body = params.containsKey("body-file")
                ? Files.readString(Path.of(params.get("body-file")), StandardCharsets.UTF_8)
                : params.getOrDefault("body", "{}");
        String warmupBody = params.containsKey("warmup-body-file")
                ? Files.readString(Path.of(params.get("warmup-body-file")), StandardCharsets.UTF_8)
                : params.getOrDefault("warmup-body", body);

        int concurrency = Integer.parseInt(params.getOrDefault("concurrency", "500"));
        int totalRequests = Integer.parseInt(params.getOrDefault("requests", "1000"));
        int uniqueUsers = Integer.parseInt(params.getOrDefault("unique-users", "600"));
        int duplicateUsers = Integer.parseInt(params.getOrDefault("duplicate-users", "80"));
        long baseUserId = Long.parseLong(params.getOrDefault("base-user-id", "2000000000000000000"));
        int warmupCount = Integer.parseInt(params.getOrDefault("warmup", "50"));
        int warmupThreads = Integer.parseInt(params.getOrDefault("warmup-threads", String.valueOf(Math.min(200, Math.max(1, concurrency)))));
        String fixedUserId = params.getOrDefault("fixed-user-id", "");
        String csvOut = params.getOrDefault("csv-out", "");

        if (url == null || url.isBlank()) {
            System.err.println("Missing --url");
            System.exit(1);
        }

        // Dedicated thread pool for HttpClient async I/O + workers so client never bottlenecks
        ExecutorService httpExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "httpclient-io");
            t.setDaemon(true);
            return t;
        });

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .executor(httpExecutor)
                .build();

        URI targetUri = URI.create(url);
        URI warmupUri = URI.create(warmupUrl);

        System.out.printf("=== LOAD TEST CONFIG ===%n");
        System.out.printf("MODE=%s%nURL=%s%nCONCURRENCY=%d%nTOTAL_REQUESTS=%d%nWARMUP=%d%n",
                mode, url, concurrency, totalRequests, warmupCount);
        if ("redeem".equals(mode)) {
            System.out.printf("UNIQUE_USERS=%d%nDUPLICATE_USERS_POOL=%d%nBASE_USER_ID=%d%n",
                    uniqueUsers, duplicateUsers, baseUserId);
        } else {
            System.out.printf("FIXED_USER_ID=%s%n", fixedUserId);
        }

        // Phase 1: Warm-up (pre-warm JVM JIT, HTTP keep-alive connection pool, Tomcat thread pool, HikariCP/Lettuce/RocketMQ connections)
        if (warmupCount > 0) {
            long wStart = System.nanoTime();
            int wThreads = Math.min(warmupThreads, Math.max(1, warmupCount));
            ExecutorService wPool = Executors.newFixedThreadPool(wThreads);
            CountDownLatch wDone = new CountDownLatch(warmupCount);
            AtomicInteger wOk = new AtomicInteger();
            for (int i = 0; i < warmupCount; i++) {
                final int idx = i;
                wPool.submit(() -> {
                    try {
                        HttpRequest.Builder rb = HttpRequest.newBuilder(warmupUri)
                                .timeout(Duration.ofSeconds(15))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(warmupBody, StandardCharsets.UTF_8));
                        if (!fixedUserId.isBlank()) {
                            rb.header("X-User-Id", fixedUserId);
                        } else {
                            rb.header("X-User-Id", String.valueOf(baseUserId - 100_000L - idx));
                        }
                        HttpResponse<String> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString());
                        if (resp.statusCode() == 200) {
                            wOk.incrementAndGet();
                        }
                    } catch (Exception ignored) {
                    } finally {
                        wDone.countDown();
                    }
                });
            }
            wDone.await();
            wPool.shutdownNow();
            double wMs = (System.nanoTime() - wStart) / 1_000_000.0;
            System.out.printf("WARMUP_DONE count=%d http200=%d elapsed_ms=%.2f%n", warmupCount, wOk.get(), wMs);
        }

        // Build deterministic request user list for Experiment 1 (unique users + duplicate malicious requests)
        String[] requestUserIds = new String[totalRequests];
        if ("redeem".equals(mode)) {
            for (int i = 0; i < totalRequests; i++) {
                if (i < uniqueUsers) {
                    requestUserIds[i] = String.valueOf(baseUserId + i);
                } else {
                    // Duplicate malicious requests targeting the first `duplicateUsers` accounts repeatedly
                    int dupIdx = (i - uniqueUsers) % Math.max(1, duplicateUsers);
                    requestUserIds[i] = String.valueOf(baseUserId + dupIdx);
                }
            }
            // Deterministic Fisher-Yates shuffle so unique & duplicate requests interleave realistically
            long seed = 20261120L;
            for (int i = totalRequests - 1; i > 0; i--) {
                seed = (seed * 6364136223846793005L + 1442695040888963407L);
                int j = (int) (Math.floorMod(seed, i + 1));
                String tmp = requestUserIds[i];
                requestUserIds[i] = requestUserIds[j];
                requestUserIds[j] = tmp;
            }
        } else {
            Arrays.fill(requestUserIds, fixedUserId);
        }

        // Phase 2: Measured run with CountDownLatch aligned burst start
        double[] latenciesMs = new double[totalRequests];
        int[] httpStatuses = new int[totalRequests];
        String[] bizCodes = new String[totalRequests];
        String[] bizMessages = new String[totalRequests];

        AtomicInteger nextIndex = new AtomicInteger(0);
        CountDownLatch readyLatch = new CountDownLatch(concurrency);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(concurrency);

        ConcurrentHashMap<String, AtomicInteger> outcomeCounts = new ConcurrentHashMap<>();
        ExecutorService workers = Executors.newFixedThreadPool(concurrency);

        for (int t = 0; t < concurrency; t++) {
            workers.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    while (true) {
                        int idx = nextIndex.getAndIncrement();
                        if (idx >= totalRequests) {
                            break;
                        }
                        String uid = requestUserIds[idx];
                        HttpRequest.Builder rb = HttpRequest.newBuilder(targetUri)
                                .timeout(Duration.ofSeconds(30))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
                        if (uid != null && !uid.isBlank()) {
                            rb.header("X-User-Id", uid);
                        }
                        long reqStart = System.nanoTime();
                        try {
                            HttpResponse<String> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString());
                            long reqEnd = System.nanoTime();
                            latenciesMs[idx] = (reqEnd - reqStart) / 1_000_000.0;
                            httpStatuses[idx] = resp.statusCode();
                            String respBody = resp.body() == null ? "" : resp.body();
                            String code = extractJsonStringField(respBody, "code");
                            String msg = extractJsonStringField(respBody, "message");
                            bizCodes[idx] = code;
                            bizMessages[idx] = msg;
                            String outcomeKey = "HTTP_" + resp.statusCode() + "|CODE_" + code + "|MSG_" + (msg.isEmpty() ? "OK" : msg);
                            outcomeCounts.computeIfAbsent(outcomeKey, k -> new AtomicInteger()).incrementAndGet();
                        } catch (Exception ex) {
                            long reqEnd = System.nanoTime();
                            latenciesMs[idx] = (reqEnd - reqStart) / 1_000_000.0;
                            httpStatuses[idx] = -1;
                            bizCodes[idx] = "EXCEPTION";
                            bizMessages[idx] = ex.getClass().getSimpleName() + ":" + ex.getMessage();
                            String outcomeKey = "EXCEPTION|" + ex.getClass().getSimpleName();
                            outcomeCounts.computeIfAbsent(outcomeKey, k -> new AtomicInteger()).incrementAndGet();
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // Wait until all worker threads are parked on startLatch
        readyLatch.await();
        long benchStartNs = System.nanoTime();
        startLatch.countDown();
        doneLatch.await();
        long benchEndNs = System.nanoTime();

        workers.shutdownNow();
        httpExecutor.shutdownNow();

        double totalElapsedMs = (benchEndNs - benchStartNs) / 1_000_000.0;
        double qps = totalRequests / (totalElapsedMs / 1000.0);

        // Save per-request CSV if requested
        if (!csvOut.isBlank()) {
            File f = new File(csvOut);
            if (f.getParentFile() != null) {
                f.getParentFile().mkdirs();
            }
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(f, StandardCharsets.UTF_8))) {
                bw.write("req_idx,user_id,http_status,biz_code,latency_ms,biz_message\n");
                for (int i = 0; i < totalRequests; i++) {
                    String safeMsg = bizMessages[i] == null ? "" : bizMessages[i].replace(",", ";").replace("\n", " ");
                    bw.write(String.format("%d,%s,%d,%s,%.4f,%s%n",
                            i, requestUserIds[i], httpStatuses[i], bizCodes[i], latenciesMs[i], safeMsg));
                }
            }
        }

        // Statistics
        int httpSuccess = 0;
        int httpError = 0;
        int bizSuccess = 0;
        int bizReject = 0;
        double sumMs = 0.0;
        for (int i = 0; i < totalRequests; i++) {
            sumMs += latenciesMs[i];
            if (httpStatuses[i] == 200) {
                httpSuccess++;
                if ("0".equals(bizCodes[i])) {
                    bizSuccess++;
                } else {
                    bizReject++;
                }
            } else {
                httpError++;
            }
        }

        double[] sorted = Arrays.copyOf(latenciesMs, latenciesMs.length);
        Arrays.sort(sorted);

        double avgMs = sumMs / totalRequests;
        double minMs = sorted[0];
        double p50Ms = percentile(sorted, 0.50);
        double p90Ms = percentile(sorted, 0.90);
        double p95Ms = percentile(sorted, 0.95);
        double p99Ms = percentile(sorted, 0.99);
        double maxMs = sorted[sorted.length - 1];
        double httpErrorRatePct = (httpError * 100.0) / totalRequests;

        System.out.printf("=== LOAD TEST SUMMARY ===%n");
        System.out.printf("TOTAL_REQUESTS=%d%n", totalRequests);
        System.out.printf("CONCURRENCY=%d%n", concurrency);
        System.out.printf("TOTAL_ELAPSED_MS=%.2f%n", totalElapsedMs);
        System.out.printf("QPS=%.2f%n", qps);
        System.out.printf("HTTP_200=%d%n", httpSuccess);
        System.out.printf("HTTP_ERROR=%d%n", httpError);
        System.out.printf("HTTP_ERROR_RATE_PCT=%.2f%%%n", httpErrorRatePct);
        System.out.printf("BIZ_SUCCESS_CODE_0=%d%n", bizSuccess);
        System.out.printf("BIZ_REJECT_NON_0=%d%n", bizReject);
        System.out.printf("AVG_MS=%.3f%n", avgMs);
        System.out.printf("MIN_MS=%.3f%n", minMs);
        System.out.printf("P50_MS=%.3f%n", p50Ms);
        System.out.printf("P90_MS=%.3f%n", p90Ms);
        System.out.printf("P95_MS=%.3f%n", p95Ms);
        System.out.printf("P99_MS=%.3f%n", p99Ms);
        System.out.printf("MAX_MS=%.3f%n", maxMs);
        System.out.println("=== OUTCOME BREAKDOWN ===");
        outcomeCounts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> System.out.printf("OUTCOME %s => %d%n", e.getKey(), e.getValue().get()));
    }

    private static double percentile(double[] sorted, double p) {
        if (sorted.length == 0) return 0.0;
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[idx];
    }

    private static String extractJsonStringField(String json, String field) {
        if (json == null || json.isEmpty()) return "";
        String key = "\"" + field + "\":";
        int pos = json.indexOf(key);
        if (pos < 0) return "";
        int start = pos + key.length();
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) start++;
        if (start >= json.length()) return "";
        if (json.charAt(start) == 'n' && json.startsWith("null", start)) return "";
        if (json.charAt(start) == '"') {
            int end = json.indexOf('"', start + 1);
            return end > start ? json.substring(start + 1, end) : "";
        }
        int end = start;
        while (end < json.length() && json.charAt(end) != ',' && json.charAt(end) != '}') end++;
        return json.substring(start, end).trim();
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--")) {
                int eq = a.indexOf('=');
                if (eq > 0) {
                    map.put(a.substring(2, eq), a.substring(eq + 1));
                } else if (i + 1 < args.length) {
                    map.put(a.substring(2), args[++i]);
                }
            }
        }
        return map;
    }
}
