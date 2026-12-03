package com.nageoffer.onecoupon.engine.benchmark;

import cn.hutool.core.date.DateTime;
import cn.hutool.core.date.DateUtil;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.toolkit.SqlHelper;
import com.nageoffer.onecoupon.engine.common.context.UserContext;
import com.nageoffer.onecoupon.engine.common.enums.CouponTemplateStatusEnum;
import com.nageoffer.onecoupon.engine.common.enums.UserCouponStatusEnum;
import com.nageoffer.onecoupon.engine.dao.entity.CouponTemplateDO;
import com.nageoffer.onecoupon.engine.dao.entity.UserCouponDO;
import com.nageoffer.onecoupon.engine.dao.mapper.CouponTemplateMapper;
import com.nageoffer.onecoupon.engine.dao.mapper.UserCouponMapper;
import com.nageoffer.onecoupon.engine.dto.req.CouponTemplateRedeemReqDTO;
import com.nageoffer.onecoupon.framework.exception.ClientException;
import com.nageoffer.onecoupon.framework.exception.ServiceException;
import com.nageoffer.onecoupon.framework.result.Result;
import com.nageoffer.onecoupon.framework.web.Results;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Date;

/**
 * 实验一对照组（优化前基线）：直接查 MySQL 校验 + 数据库条件扣减 + 同步写入用户领券表（无 Redis Lua 预扣、无 RocketMQ 异步削峰）
 * 仅存于 benchmark/ 隔离目录，不污染核心业务源码。
 */
@RestController
public class BenchmarkBaselineRedeemController {

    private final CouponTemplateMapper couponTemplateMapper;
    private final UserCouponMapper userCouponMapper;
    private final TransactionTemplate transactionTemplate;

    public BenchmarkBaselineRedeemController(
            CouponTemplateMapper couponTemplateMapper,
            UserCouponMapper userCouponMapper,
            TransactionTemplate transactionTemplate) {
        this.couponTemplateMapper = couponTemplateMapper;
        this.userCouponMapper = userCouponMapper;
        this.transactionTemplate = transactionTemplate;
    }

    @GetMapping("/api/benchmark/health")
    public Result<String> health() {
        return Results.success("OK");
    }

    @PostMapping("/api/benchmark/user-coupon/redeem-db-baseline")
    public Result<Void> redeemDbBaseline(@RequestBody CouponTemplateRedeemReqDTO requestParam) {
        long shopNumber = Long.parseLong(requestParam.getShopNumber());
        long couponTemplateId = Long.parseLong(requestParam.getCouponTemplateId());
        long userId = Long.parseLong(UserContext.getUserId());

        // 1. 直接查询数据库优惠券模板（无缓存）
        LambdaQueryWrapper<CouponTemplateDO> templateQuery = Wrappers.lambdaQuery(CouponTemplateDO.class)
                .eq(CouponTemplateDO::getShopNumber, shopNumber)
                .eq(CouponTemplateDO::getId, couponTemplateId)
                .eq(CouponTemplateDO::getStatus, CouponTemplateStatusEnum.ACTIVE.getStatus());
        CouponTemplateDO couponTemplate = couponTemplateMapper.selectOne(templateQuery);
        if (couponTemplate == null) {
            throw new ClientException("优惠券模板不存在或已过期");
        }

        // 2. 校验活动有效期
        Date now = new Date();
        if (!DateUtil.isIn(now, couponTemplate.getValidStartTime(), couponTemplate.getValidEndTime())) {
            throw new ClientException("不满足优惠券领取时间");
        }
        if (couponTemplate.getStock() == null || couponTemplate.getStock() <= 0) {
            throw new ServiceException("优惠券已被领取完啦");
        }

        // 3. 直接查库校验用户限领次数
        JSONObject receiveRule = JSON.parseObject(couponTemplate.getReceiveRule());
        int limitPerPerson = receiveRule.getIntValue("limitPerPerson");
        Long receivedCount = userCouponMapper.selectCount(Wrappers.lambdaQuery(UserCouponDO.class)
                .eq(UserCouponDO::getUserId, userId)
                .eq(UserCouponDO::getCouponTemplateId, couponTemplateId));
        int currentReceived = receivedCount == null ? 0 : receivedCount.intValue();
        if (currentReceived >= limitPerPerson) {
            throw new ServiceException("用户已经达到领取上限");
        }

        // 4. 事务内同步条件扣减库存 + 插入用户领券记录（依赖数据库行锁 + 联合唯一索引防超卖与重复领）
        DateTime validEndTime = DateUtil.offsetHour(now, JSON.parseObject(couponTemplate.getConsumeRule()).getInteger("validityPeriod"));
        transactionTemplate.executeWithoutResult(status -> {
            try {
                int decremented = couponTemplateMapper.decrementCouponTemplateStock(shopNumber, couponTemplateId, 1L);
                if (!SqlHelper.retBool(decremented)) {
                    throw new ServiceException("优惠券已被领取完啦");
                }

                UserCouponDO userCouponDO = UserCouponDO.builder()
                        .couponTemplateId(couponTemplateId)
                        .userId(userId)
                        .source(requestParam.getSource())
                        .receiveCount(currentReceived + 1)
                        .status(UserCouponStatusEnum.UNUSED.getCode())
                        .receiveTime(now)
                        .validStartTime(now)
                        .validEndTime(validEndTime)
                        .build();
                userCouponMapper.insert(userCouponDO);
            } catch (Exception ex) {
                status.setRollbackOnly();
                if (ex instanceof ServiceException) {
                    throw (ServiceException) ex;
                }
                if (ex instanceof DuplicateKeyException) {
                    throw new ServiceException("用户重复领取优惠券");
                }
                throw new ServiceException("优惠券领取异常，请稍候再试");
            }
        });

        return Results.success();
    }
}
