package com.nageoffer.onecoupon.benchmark.excel;

import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.context.AnalysisContext;
import com.alibaba.excel.event.AnalysisEventListener;
import com.nageoffer.onecoupon.distribution.service.handler.excel.CouponTaskExcelObject;
import com.nageoffer.onecoupon.merchant.admin.service.handler.excel.RowCountListener;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.File;
import java.io.FileInputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实验二：批量发券大文件 Excel 解析内存对比测试器
 * 支持 3 种独立 JVM 模式（相同 -Xms256m -Xmx512m 参数下分别启动独立进程）：
 *  - poi          : 优化前对照组，Apache POI XSSFWorkbook 全量加载 DOM 并解析所有行
 *  - easyexcel    : 实验组（distribution 链路同款），EasyExcel 流式按行解析为 CouponTaskExcelObject
 *  - easyexcel-cnt: 实验组（merchant-admin 链路同款），EasyExcel + 项目原生 RowCountListener 流式行数统计
 */
public class ExcelMemoryBenchmark {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: ExcelMemoryBenchmark <poi|easyexcel|easyexcel-cnt> <xlsxPath>");
            System.exit(2);
        }
        String mode = args[0].trim().toLowerCase();
        String filePath = args[1];
        File file = new File(filePath);
        if (!file.exists()) {
            System.err.println("File not found: " + filePath);
            System.exit(3);
        }

        MemoryMXBean memoryMXBean = ManagementFactory.getMemoryMXBean();
        List<GarbageCollectorMXBean> gcBeans = ManagementFactory.getGarbageCollectorMXBeans();

        // Reset peaks before measurement
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                pool.resetPeakUsage();
            }
        }

        AtomicLong sampledPeakHeapBytes = new AtomicLong(memoryMXBean.getHeapMemoryUsage().getUsed());
        ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "heap-sampler");
            t.setDaemon(true);
            return t;
        });

        long startWallMs = System.currentTimeMillis();
        long startGcCount = totalGcCount(gcBeans);
        long startGcTimeMs = totalGcTimeMs(gcBeans);

        System.out.printf("=== EXCEL BENCHMARK START ===%n");
        System.out.printf("PID=%d%nMODE=%s%nFILE=%s%nFILE_SIZE_MB=%.2f%nMAX_HEAP_MB=%.2f%n",
                ProcessHandle.current().pid(),
                mode,
                file.getAbsolutePath(),
                file.length() / (1024.0 * 1024.0),
                memoryMXBean.getHeapMemoryUsage().getMax() / (1024.0 * 1024.0));

        sampler.scheduleAtFixedRate(() -> {
            long used = memoryMXBean.getHeapMemoryUsage().getUsed();
            sampledPeakHeapBytes.accumulateAndGet(used, Math::max);
            long elapsed = System.currentTimeMillis() - startWallMs;
            System.out.printf("SAMPLE elapsed_ms=%d heap_used_mb=%.2f heap_committed_mb=%.2f%n",
                    elapsed,
                    used / (1024.0 * 1024.0),
                    memoryMXBean.getHeapMemoryUsage().getCommitted() / (1024.0 * 1024.0));
        }, 0, 100, TimeUnit.MILLISECONDS);

        long parsedRows = 0;
        long checksum = 0;
        boolean oomTriggered = false;
        String errorMessage = "NONE";

        try {
            if ("poi".equals(mode)) {
                // 对照组：Apache POI XSSF 全量加载工作簿到堆内存，并构建业务行列表
                try (FileInputStream fis = new FileInputStream(file);
                     XSSFWorkbook workbook = new XSSFWorkbook(fis)) {
                    Sheet sheet = workbook.getSheetAt(0);
                    DataFormatter formatter = new DataFormatter();
                    List<CouponTaskExcelObject> allRows = new ArrayList<>(Math.max(16, sheet.getLastRowNum()));
                    int lastRowNum = sheet.getLastRowNum();
                    for (int r = 1; r <= lastRowNum; r++) {
                        Row row = sheet.getRow(r);
                        if (row == null) {
                            continue;
                        }
                        CouponTaskExcelObject obj = new CouponTaskExcelObject();
                        Cell c0 = row.getCell(0);
                        Cell c1 = row.getCell(1);
                        Cell c2 = row.getCell(2);
                        obj.setUserId(c0 == null ? "" : formatter.formatCellValue(c0));
                        obj.setPhone(c1 == null ? "" : formatter.formatCellValue(c1));
                        obj.setMail(c2 == null ? "" : formatter.formatCellValue(c2));
                        allRows.add(obj);
                        parsedRows++;
                        checksum += obj.getUserId().length();
                    }
                    // Capture peak while workbook & parsed list are still live
                    sampledPeakHeapBytes.accumulateAndGet(memoryMXBean.getHeapMemoryUsage().getUsed(), Math::max);
                    System.out.printf("POI_LIST_SIZE=%d%n", allRows.size());
                }
            } else if ("easyexcel".equals(mode)) {
                // 实验组：项目 distribution 模块同款 EasyExcel 流式逐行解析（SAX + 逐行回调即释放）
                final long[] counter = new long[]{0, 0};
                AnalysisEventListener<CouponTaskExcelObject> listener = new AnalysisEventListener<>() {
                    @Override
                    public void invoke(CouponTaskExcelObject data, AnalysisContext context) {
                        counter[0]++;
                        if (data.getUserId() != null) {
                            counter[1] += data.getUserId().length();
                        }
                    }

                    @Override
                    public void doAfterAllAnalysed(AnalysisContext context) {
                        // streaming done
                    }
                };
                EasyExcel.read(file, CouponTaskExcelObject.class, listener).sheet().doRead();
                parsedRows = counter[0];
                checksum = counter[1];
            } else if ("easyexcel-cnt".equals(mode)) {
                // 实验组：直接调用项目 merchant-admin 模块原生 RowCountListener
                RowCountListener listener = new RowCountListener();
                EasyExcel.read(file, listener).sheet().doRead();
                parsedRows = listener.getRowCount();
            } else {
                throw new IllegalArgumentException("Unknown mode: " + mode);
            }
        } catch (OutOfMemoryError oom) {
            oomTriggered = true;
            errorMessage = oom.getClass().getName() + ": " + oom.getMessage();
            sampledPeakHeapBytes.accumulateAndGet(memoryMXBean.getHeapMemoryUsage().getUsed(), Math::max);
        } catch (Throwable t) {
            if (isOom(t)) {
                oomTriggered = true;
            }
            errorMessage = t.getClass().getName() + ": " + t.getMessage();
            sampledPeakHeapBytes.accumulateAndGet(memoryMXBean.getHeapMemoryUsage().getUsed(), Math::max);
        } finally {
            sampler.shutdownNow();
        }

        long elapsedMs = System.currentTimeMillis() - startWallMs;
        long gcCountDelta = totalGcCount(gcBeans) - startGcCount;
        long gcTimeDeltaMs = totalGcTimeMs(gcBeans) - startGcTimeMs;

        // Sum peak of heap pools (upper-bound pool peaks) AND live sampled peak heap
        double sumPoolPeakMb = 0.0;
        StringBuilder poolDetails = new StringBuilder();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                MemoryUsage peak = pool.getPeakUsage();
                double peakMb = peak.getUsed() / (1024.0 * 1024.0);
                sumPoolPeakMb += peakMb;
                if (!poolDetails.isEmpty()) poolDetails.append("; ");
                poolDetails.append(pool.getName()).append("=").append(String.format("%.2fMB", peakMb));
            }
        }

        StringBuilder gcDetails = new StringBuilder();
        for (GarbageCollectorMXBean gc : gcBeans) {
            if (!gcDetails.isEmpty()) gcDetails.append("; ");
            gcDetails.append(gc.getName())
                    .append("(count=").append(gc.getCollectionCount())
                    .append(",time_ms=").append(gc.getCollectionTime()).append(")");
        }

        System.out.printf("=== EXCEL BENCHMARK SUMMARY ===%n");
        System.out.printf("MODE=%s%n", mode);
        System.out.printf("PARSED_ROWS=%d%n", parsedRows);
        System.out.printf("CHECKSUM=%d%n", checksum);
        System.out.printf("ELAPSED_MS=%d%n", elapsedMs);
        System.out.printf("OOM_TRIGGERED=%s%n", oomTriggered);
        System.out.printf("ERROR=%s%n", errorMessage);
        System.out.printf("SAMPLED_PEAK_HEAP_MB=%.2f%n", sampledPeakHeapBytes.get() / (1024.0 * 1024.0));
        System.out.printf("POOL_PEAK_SUM_MB=%.2f%n", sumPoolPeakMb);
        System.out.printf("POOL_PEAKS=%s%n", poolDetails);
        System.out.printf("GC_COUNT_TOTAL=%d%n", gcCountDelta);
        System.out.printf("GC_TIME_MS_TOTAL=%d%n", gcTimeDeltaMs);
        System.out.printf("GC_DETAILS=%s%n", gcDetails);
    }

    private static boolean isOom(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof OutOfMemoryError) return true;
            cur = cur.getCause();
        }
        return false;
    }

    private static long totalGcCount(List<GarbageCollectorMXBean> gcBeans) {
        long sum = 0;
        for (GarbageCollectorMXBean gc : gcBeans) {
            long c = gc.getCollectionCount();
            if (c > 0) sum += c;
        }
        return sum;
    }

    private static long totalGcTimeMs(List<GarbageCollectorMXBean> gcBeans) {
        long sum = 0;
        for (GarbageCollectorMXBean gc : gcBeans) {
            long t = gc.getCollectionTime();
            if (t > 0) sum += t;
        }
        return sum;
    }
}
