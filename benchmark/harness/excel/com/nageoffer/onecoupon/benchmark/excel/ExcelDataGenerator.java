package com.nageoffer.onecoupon.benchmark.excel;

import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.ExcelWriter;
import com.alibaba.excel.write.metadata.WriteSheet;
import com.nageoffer.onecoupon.distribution.service.handler.excel.CouponTaskExcelObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 实验二测试数据生成器：使用 EasyExcel 分批写出 10 万行优惠券推送用户 Excel 文件（三列：用户ID / 手机号 / 邮箱）。
 */
public class ExcelDataGenerator {
    public static void main(String[] args) {
        String outputPath = args.length > 0 ? args[0] : "benchmark/data/coupon_task_100k.xlsx";
        int totalRows = args.length > 1 ? Integer.parseInt(args[1]) : 100_000;
        int batchSize = 10_000;

        File outFile = new File(outputPath);
        if (outFile.getParentFile() != null) {
            outFile.getParentFile().mkdirs();
        }

        long startMs = System.currentTimeMillis();
        long baseUserId = 1900000000000000000L;

        try (ExcelWriter writer = EasyExcel.write(outFile, CouponTaskExcelObject.class).build()) {
            WriteSheet sheet = EasyExcel.writerSheet("优惠券推送列表").build();
            int written = 0;
            while (written < totalRows) {
                int currentBatch = Math.min(batchSize, totalRows - written);
                List<CouponTaskExcelObject> rows = new ArrayList<>(currentBatch);
                for (int i = 0; i < currentBatch; i++) {
                    long seq = written + i + 1L;
                    CouponTaskExcelObject obj = new CouponTaskExcelObject();
                    obj.setUserId(String.valueOf(baseUserId + seq));
                    obj.setPhone(String.format("138%08d", seq));
                    obj.setMail(String.format("user_%07d@onecoupon.test", seq));
                    rows.add(obj);
                }
                writer.write(rows, sheet);
                written += currentBatch;
            }
        }

        long elapsedMs = System.currentTimeMillis() - startMs;
        System.out.printf("GENERATED_FILE=%s%nROWS=%d%nSIZE_BYTES=%d%nSIZE_MB=%.2f%nELAPSED_MS=%d%n",
                outFile.getAbsolutePath(), totalRows, outFile.length(), outFile.length() / (1024.0 * 1024.0), elapsedMs);
    }
}
