package com.xiandou.service;

import com.xiandou.common.Result;
import com.xiandou.mapper.SeckillActivityMapper;
import com.xiandou.mapper.SeckillOrderMapper;
import com.xiandou.model.Product;
import com.xiandou.model.SeckillActivity;
import com.xiandou.model.SeckillOrder;
import com.xiandou.model.Store;
import static com.xiandou.service.SeckillStockService.STOCK_PREFIX;
import static com.xiandou.service.SeckillStockService.USER_SET_PREFIX;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class SeckillService {

    private final SeckillActivityMapper activityMapper;
    private final SeckillOrderMapper orderMapper;
    private final SeckillStockService stockService;
    private final MockDataService mockData;
    private final StringRedisTemplate redisTemplate;

    public SeckillService(SeckillActivityMapper activityMapper, SeckillOrderMapper orderMapper,
                           SeckillStockService stockService, MockDataService mockData,
                           StringRedisTemplate redisTemplate) {
        this.activityMapper = activityMapper;
        this.orderMapper = orderMapper;
        this.stockService = stockService;
        this.mockData = mockData;
        this.redisTemplate = redisTemplate;
    }

    private static final String REMIND_PREFIX = "seckill:remind:";
    private static final String REMIND_CFG_PREFIX = "seckill:remind:cfg:";
    private static final String REMIND_FIRED_PREFIX = "seckill:remind:fired:";

    /** 秒杀活动列表（进行中 + 待开始） */
    public List<Map<String, Object>> getList() {
        List<SeckillActivity> activities = activityMapper.selectList(null);
        LocalDateTime now = LocalDateTime.now();
        return activities.stream()
                .filter(a -> a.getStartTime() != null && a.getEndTime() != null)
                .filter(a -> now.isBefore(a.getEndTime())) // 未结束的都展示
                .map(this::toVO)
                .collect(Collectors.toList());
    }

    /** 秒杀活动详情 */
    public Map<String, Object> getDetail(Long activityId) {
        SeckillActivity activity = activityMapper.selectById(activityId);
        if (activity == null) return null;
        return toVO(activity);
    }

    /** 执行秒杀（热路径：0 次 H2 读） */
    @Transactional
    public Result<SeckillOrder> flashSale(Long userId, Long activityId) {
        // 1. 校验活动是否有效 — Redis 中库存 Key 存在即说明活动进行中
        String stockKey = STOCK_PREFIX + activityId;
        Boolean keyExists = redisTemplate.hasKey(stockKey);
        if (keyExists == null || !keyExists) {
            return Result.fail("活动不存在或尚未开始");
        }

        // 2. 防重校验 — Redis Set 原子写入，不存在则加入
        String userSetKey = USER_SET_PREFIX + activityId;
        Long added = redisTemplate.opsForSet().add(userSetKey, String.valueOf(userId));
        if (added == null || added == 0) {
            return Result.fail("您已参与该活动");
        }

        // 3. Redis 原子扣减库存
        long stockResult = stockService.deductStock(activityId, 1);
        if (stockResult < 0) {
            // 扣减失败，回滚用户标记
            redisTemplate.opsForSet().remove(userSetKey, String.valueOf(userId));
            return Result.fail("已售罄");
        }

        // 4. H2 插入订单 + 更新库存（唯一落库操作）
        try {
            SeckillActivity activity = activityMapper.selectById(activityId);
            SeckillOrder order = new SeckillOrder(activityId, activity.getProductId(), userId, activity.getSeckillPrice());
            orderMapper.insert(order);
            activity.setRemainStock(activity.getRemainStock() - 1);
            activityMapper.updateById(activity);
            return Result.success(order);
        } catch (Exception e) {
            // 回滚 Redis 库存 + 用户标记
            stockService.rollbackStock(activityId, 1);
            redisTemplate.opsForSet().remove(userSetKey, String.valueOf(userId));
            return Result.fail("下单失败，请重试");
        }
    }

    // ==================== 提醒相关 ====================

    /** 注册秒杀提醒 */
    public void subscribeRemind(Long userId, Long activityId, int remindMinutes) {
        redisTemplate.opsForSet().add(REMIND_PREFIX + userId, String.valueOf(activityId));
        redisTemplate.opsForHash().put(REMIND_CFG_PREFIX + activityId, "remindMinutes", String.valueOf(remindMinutes));
    }

    /** 取消秒杀提醒 */
    public void unsubscribeRemind(Long userId, Long activityId) {
        redisTemplate.opsForSet().remove(REMIND_PREFIX + userId, String.valueOf(activityId));
        redisTemplate.delete(REMIND_CFG_PREFIX + activityId);
    }

    /** 查询待触发的提醒列表 */
    public List<Map<String, Object>> getPendingReminds(Long userId) {
        Set<String> activityIds = redisTemplate.opsForSet().members(REMIND_PREFIX + userId);
        if (activityIds == null || activityIds.isEmpty()) return List.of();

        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> result = new ArrayList<>();

        for (String idStr : activityIds) {
            Long activityId = Long.valueOf(idStr);
            SeckillActivity activity = activityMapper.selectById(activityId);
            if (activity == null || activity.getStartTime() == null) continue;
            if (activity.getEndTime() != null && !now.isBefore(activity.getEndTime())) continue; // 已结束

            // 检查是否已弹窗
            Boolean isFired = redisTemplate.opsForSet().isMember(REMIND_FIRED_PREFIX + userId, idStr);
            if (Boolean.TRUE.equals(isFired)) continue;

            // 获取提醒提前分钟数
            Object cfg = redisTemplate.opsForHash().get(REMIND_CFG_PREFIX + activityId, "remindMinutes");
            int remindMin = cfg != null ? Integer.parseInt((String) cfg) : 5;

            // 是否到达提醒时间
            LocalDateTime remindTime = activity.getStartTime().minusMinutes(remindMin);
            if (now.isAfter(remindTime) || now.isEqual(remindTime)) {
                result.add(toVO(activity));
            }
        }
        return result;
    }

    /** 标记提醒已弹窗 */
    public void markRemindFired(Long userId, Long activityId) {
        redisTemplate.opsForSet().add(REMIND_FIRED_PREFIX + userId, String.valueOf(activityId));
    }

    private Map<String, Object> toVO(SeckillActivity activity) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", activity.getId());
        vo.put("productId", activity.getProductId());
        vo.put("seckillPrice", activity.getSeckillPrice());
        vo.put("totalStock", activity.getTotalStock());

        long redisStock = stockService.getStock(activity.getId());
        long remain = redisStock > 0 ? redisStock : activity.getRemainStock().longValue();
        vo.put("remainStock", Math.max(0, remain));

        vo.put("startTime", activity.getStartTime().toString());
        vo.put("endTime", activity.getEndTime().toString());
        vo.put("status", activity.getStatus());

        for (Store store : mockData.getStores()) {
            for (Product p : mockData.getProducts(store.getId().toString())) {
                if (p.getId().equals(activity.getProductId())) {
                    vo.put("productName", p.getName());
                    vo.put("productPrice", p.getPrice());
                    vo.put("productImage", p.getImage());
                    return vo;
                }
            }
        }
        return vo;
    }
}
