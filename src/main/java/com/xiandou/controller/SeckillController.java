package com.xiandou.controller;

import com.xiandou.common.Result;
import com.xiandou.mapper.SeckillActivityMapper;
import com.xiandou.model.SeckillActivity;
import com.xiandou.model.SeckillOrder;
import com.xiandou.service.SeckillService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/seckill")
public class SeckillController {

    private final SeckillService seckillService;
    private final SeckillActivityMapper activityMapper;

    public SeckillController(SeckillService seckillService, SeckillActivityMapper activityMapper) {
        this.seckillService = seckillService;
        this.activityMapper = activityMapper;
    }

    @GetMapping("/list")
    public Result<List<Map<String, Object>>> list() {
        return Result.success(seckillService.getList());
    }

    @GetMapping("/{activityId}")
    public Result<Map<String, Object>> detail(@PathVariable Long activityId) {
        Map<String, Object> vo = seckillService.getDetail(activityId);
        if (vo == null) {
            return Result.fail("活动不存在");
        }
        return Result.success(vo);
    }

    @PostMapping("/{activityId}")
    public Result<SeckillOrder> flashSale(@PathVariable Long activityId,
                                          @RequestHeader(value = "X-User-Id", defaultValue = "1") Long userId) {
        return seckillService.flashSale(userId, activityId);
    }

    // ==================== 提醒相关端点 ====================

    @PostMapping("/{activityId}/remind")
    public Result<Void> subscribeRemind(@PathVariable Long activityId,
                                         @RequestBody Map<String, Object> body,
                                         @RequestHeader("X-User-Id") Long userId) {
        SeckillActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            return Result.fail("活动不存在");
        }
        if (activity.getStatus() != 0) {
            return Result.fail("活动已开始或已结束，无法设置提醒");
        }
        int remindMinutes = 5;
        if (body.containsKey("remindMinutes") && body.get("remindMinutes") instanceof Number) {
            remindMinutes = ((Number) body.get("remindMinutes")).intValue();
        }
        seckillService.subscribeRemind(userId, activityId, remindMinutes);
        return Result.success(null);
    }

    @DeleteMapping("/{activityId}/remind")
    public Result<Void> unsubscribeRemind(@PathVariable Long activityId,
                                           @RequestHeader("X-User-Id") Long userId) {
        seckillService.unsubscribeRemind(userId, activityId);
        return Result.success(null);
    }

    @GetMapping("/remind/pending")
    public Result<List<Map<String, Object>>> pendingReminds(@RequestHeader("X-User-Id") Long userId) {
        return Result.success(seckillService.getPendingReminds(userId));
    }

    @PostMapping("/remind/fired")
    public Result<Void> markFired(@RequestBody Map<String, Object> body,
                                   @RequestHeader("X-User-Id") Long userId) {
        Long activityId = Long.valueOf(body.get("activityId").toString());
        seckillService.markRemindFired(userId, activityId);
        return Result.success(null);
    }
}
