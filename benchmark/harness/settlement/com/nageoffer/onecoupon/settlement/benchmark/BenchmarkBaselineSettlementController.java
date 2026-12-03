package com.nageoffer.onecoupon.settlement.benchmark;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.nageoffer.onecoupon.framework.exception.ClientException;
import com.nageoffer.onecoupon.framework.result.Result;
import com.nageoffer.onecoupon.framework.web.Results;
import com.nageoffer.onecoupon.settlement.common.context.UserContext;
import com.nageoffer.onecoupon.settlement.dto.req.QueryCouponGoodsReqDTO;
import com.nageoffer.onecoupon.settlement.dto.req.QueryCouponsReqDTO;
import com.nageoffer.onecoupon.settlement.dto.resp.CouponTemplateQueryRespDTO;
import com.nageoffer.onecoupon.settlement.dto.resp.QueryCouponsDetailRespDTO;
import com.nageoffer.onecoupon.settlement.dto.resp.QueryCouponsRespDTO;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.nageoffer.onecoupon.settlement.common.constant.EngineRedisConstant.COUPON_TEMPLATE_KEY;
import static com.nageoffer.onecoupon.settlement.common.constant.EngineRedisConstant.USER_COUPON_TEMPLATE_LIST_KEY;

/**
 * 实验三对照组（优化前基线）：循环单次查 Redis（1 + N 次 RTT）+ 单线程串行算价。
 * 仅存于 benchmark/ 隔离目录，不污染核心业务源码。
 */
@RestController
public class BenchmarkBaselineSettlementController {

    private final StringRedisTemplate stringRedisTemplate;

    public BenchmarkBaselineSettlementController(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @GetMapping("/api/benchmark/health")
    public Result<String> health() {
        return Results.success("OK");
    }

    @PostMapping("/api/benchmark/settlement/coupon-query-baseline")
    public Result<QueryCouponsRespDTO> listQueryCouponsBaseline(@RequestBody QueryCouponsReqDTO requestParam) {
        // Step 1: 1 次 RTT 获取用户优惠券列表
        Set<String> rangeUserCoupons = stringRedisTemplate.opsForZSet().range(
                String.format(USER_COUPON_TEMPLATE_LIST_KEY, UserContext.getUserId()), 0, -1);

        if (rangeUserCoupons == null || rangeUserCoupons.isEmpty()) {
            return Results.success(QueryCouponsRespDTO.builder()
                    .availableCouponList(new ArrayList<>())
                    .notAvailableCouponList(new ArrayList<>())
                    .build());
        }

        // Step 2: 循环单次查 Redis（N 次 RTT，不使用 Pipeline）
        List<Map<Object, Object>> rawCouponDataList = new ArrayList<>(rangeUserCoupons.size());
        for (String each : rangeUserCoupons) {
            String templateId = StrUtil.split(each, "_").get(0);
            String cacheKey = String.format(COUPON_TEMPLATE_KEY, templateId);
            Map<Object, Object> entries = stringRedisTemplate.opsForHash().entries(cacheKey);
            rawCouponDataList.add(entries);
        }

        // Step 3: 单线程串行解析与算价（与项目逻辑保持一致）
        List<CouponTemplateQueryRespDTO> dtoList = JSON.parseArray(JSON.toJSONString(rawCouponDataList), CouponTemplateQueryRespDTO.class);
        Map<Boolean, List<CouponTemplateQueryRespDTO>> partitioned = dtoList.stream()
                .collect(Collectors.partitioningBy(coupon -> StrUtil.isEmpty(coupon.getGoods())));

        List<CouponTemplateQueryRespDTO> goodsEmptyList = partitioned.get(true);
        List<CouponTemplateQueryRespDTO> goodsNotEmptyList = partitioned.get(false);

        List<QueryCouponsDetailRespDTO> availableCouponList = new ArrayList<>();
        List<QueryCouponsDetailRespDTO> notAvailableCouponList = new ArrayList<>();

        for (CouponTemplateQueryRespDTO each : goodsEmptyList) {
            QueryCouponsDetailRespDTO detail = BeanUtil.toBean(each, QueryCouponsDetailRespDTO.class);
            JSONObject consumeRule = JSON.parseObject(each.getConsumeRule());
            handleCouponLogic(detail, consumeRule, requestParam.getOrderAmount(), availableCouponList, notAvailableCouponList);
        }

        Map<String, QueryCouponGoodsReqDTO> goodsRequestMap = requestParam.getGoodsList().stream()
                .collect(Collectors.toMap(QueryCouponGoodsReqDTO::getGoodsNumber, Function.identity(), (a, b) -> a));
        for (CouponTemplateQueryRespDTO each : goodsNotEmptyList) {
            QueryCouponsDetailRespDTO detail = BeanUtil.toBean(each, QueryCouponsDetailRespDTO.class);
            QueryCouponGoodsReqDTO couponGoods = goodsRequestMap.get(each.getGoods());
            if (couponGoods == null) {
                notAvailableCouponList.add(detail);
            } else {
                JSONObject consumeRule = JSON.parseObject(each.getConsumeRule());
                handleCouponLogic(detail, consumeRule, couponGoods.getGoodsAmount(), availableCouponList, notAvailableCouponList);
            }
        }

        availableCouponList.sort((c1, c2) -> c2.getCouponAmount().compareTo(c1.getCouponAmount()));

        return Results.success(QueryCouponsRespDTO.builder()
                .availableCouponList(availableCouponList)
                .notAvailableCouponList(notAvailableCouponList)
                .build());
    }

    private void handleCouponLogic(QueryCouponsDetailRespDTO detail, JSONObject jsonObject, BigDecimal amount,
                                   List<QueryCouponsDetailRespDTO> availableCouponList,
                                   List<QueryCouponsDetailRespDTO> notAvailableCouponList) {
        BigDecimal termsOfUse = jsonObject.getBigDecimal("termsOfUse");
        BigDecimal maximumDiscountAmount = jsonObject.getBigDecimal("maximumDiscountAmount");

        switch (detail.getType()) {
            case 0 -> {
                detail.setCouponAmount(maximumDiscountAmount);
                availableCouponList.add(detail);
            }
            case 1 -> {
                if (amount.compareTo(termsOfUse) >= 0) {
                    detail.setCouponAmount(maximumDiscountAmount);
                    availableCouponList.add(detail);
                } else {
                    notAvailableCouponList.add(detail);
                }
            }
            case 2 -> {
                if (amount.compareTo(termsOfUse) >= 0) {
                    BigDecimal discountRate = jsonObject.getBigDecimal("discountRate");
                    BigDecimal multiply = amount.multiply(discountRate);
                    if (multiply.compareTo(maximumDiscountAmount) >= 0) {
                        detail.setCouponAmount(maximumDiscountAmount);
                    } else {
                        detail.setCouponAmount(multiply);
                    }
                    availableCouponList.add(detail);
                } else {
                    notAvailableCouponList.add(detail);
                }
            }
            default -> throw new ClientException("无效的优惠券类型");
        }
    }
}
