# 秒杀提前提醒功能设计文档

> 在现有秒杀系统基础上，为用户提供「秒杀开始前 N 分钟」的 App 内弹窗提醒能力。
> 后端 Redis 存储提醒状态，前端轮询触发弹窗。

---

## 1. 架构概览

```
┌──────────────────────┐     ┌──────────────────────────┐     ┌────────────┐
│   Vue 3 前端          │ ──> │   Spring Boot 后端        │ ──> │   Redis    │
│                      │     │                          │     │            │
│ SeckillList.vue      │     │  SeckillController (+3)  │     │ remind:Set │
│  └─ "提醒我" 按钮      │     │  SeckillService (+逻辑)   │     │ remind:Cfg │
│  └─ 轮询 pending      │     │  SeckillStockService (复⽤)│     │ remind:Fired│
│  └─ 弹窗 Modal        │     │                          │     └────────────┘
│                      │     │  X-User-Id header         │
└──────────────────────┘     └──────────────────────────┘
```

**核心原则：** Redis 存提醒订阅 + 前端轮询触发弹窗，不引入新组件库。

---

## 2. Redis 数据模型

| Key 模式 | 类型 | 说明 | 示例 |
|---------|------|------|------|
| `seckill:remind:{userId}` | Set | 用户订阅的活动ID集合 | `seckill:remind:1 → {101, 103}` |
| `seckill:remind:cfg:{activityId}` | Hash | 活动提醒配置 | `remindMinutes → "5"` |
| `seckill:remind:fired:{userId}` | Set | 已弹窗标记（防重复） | `seckill:remind:fired:1 → {101}` |

- `remindMinutes` 默认 **5 分钟**，由前端传入
- TTL：随活动结束时间 + 1 小时兜底（参考 `SeckillStockService.warmUpStock` 模式）

---

## 3. 后端 API

### 3.1 注册提醒

```
POST /api/seckill/{activityId}/remind
Header: X-User-Id: 1
Body: { "remindMinutes": 5 }
→ Result<Void>
```

逻辑：校验活动存在且 `status=0`（待开始）→ 写入 `remind` Set + `remind:cfg` Hash。

### 3.2 取消提醒

```
DELETE /api/seckill/{activityId}/remind
Header: X-User-Id: 1
→ Result<Void>
```

逻辑：从 `remind` Set 移除，清理对应配置。

### 3.3 查询待触发提醒

```
GET /api/seckill/remind/pending
Header: X-User-Id: 1
→ Result<List<{ activityId, productName, seckillPrice, productImage, startTime }>>
```

逻辑：遍历 `remind` Set → 检查 `now >= startTime - remindMinutes` 且不在 `fired` Set 中 → 返回匹配列表。

### 3.4 标记已弹窗

```
POST /api/seckill/remind/fired
Header: X-User-Id: 1
Body: { "activityId": 101 }
→ Result<Void>
```

逻辑：将 activityId 加入 `fired` Set，下次轮询不再返回。

### 3.5 getList 调整

现有 `SeckillService.getList()` 过滤改为：**`status=1（进行中）` 或 `(status=0 且 未结束)`**，不再只显示进行中。

前端通过 `status` 字段区分展示样式。

---

## 4. 前端改动

### 4.1 SeckillList.vue

**列表双态展示：**

| status | 展示 | 操作按钮 |
|--------|------|---------|
| 1（进行中） | 与现有一致 + 倒计时「距结束 XX」 | 「立即抢购」→ 跳详情 |
| 0（待开始） | 同款卡片 + 「距开始 XX:XX」倒计时 | 「🔔 提醒我」/「✓ 已提醒」|

**「提醒我」按钮逻辑：**
- 页面加载时查询用户已订阅列表 `GET /api/seckill/remind/pending`（空集合即可）
- 未订阅 → 红色实心按钮
- 已订阅 → 灰色「✓ 已提醒」，点击可取消
- 点击调 `POST /api/seckill/{id}/remind`
- 取消调 `DELETE /api/seckill/{id}/remind`

**轮询逻辑：**
- `onMounted` 启动定时器，每 **15 秒** 调用 `/api/seckill/remind/pending`
- 返回非空列表 → 弹出提醒 Modal
- Modal 关闭后调用 `POST /api/seckill/remind/fired`

### 4.2 提醒弹窗 Modal

与 SeckillList 同页面内实现，无需新路由：

```
┌─────────────────────────────────┐
│         🔔 秒杀即将开始          │
│                                 │
│   [商品图片]                     │
│   商品名称                       │
│   秒杀价 ¥XX.X                   │
│   距开始还有 X 分 X 秒            │
│                                 │
│  ┌──────────┐  ┌──────────┐    │
│  │   知道了   │  │  去抢购  │    │
│  └──────────┘  └──────────┘    │
└─────────────────────────────────┘
```

- 半透明遮罩，居中弹窗
- 「去抢购」→ `router.push(/seckill/{id})`
- 「知道了」→ 关闭 + 调用 fired 标记

---

## 5. 边界处理

| 场景 | 处理方式 |
|------|---------|
| 已订阅但活动已结束 | 轮询时过滤 + 自动清理 remind Set |
| 用户取消后又重新订阅 | 重新写入 Set（Set 天然去重）|
| 秒杀开始后才进入页面 | 看不到"提醒我"，只看到"立即抢购"|
| 同一活动多设备订阅 | 按 userId 隔离，互不影响 |
| 提醒弹窗后用户未操作 | 下次轮询同一活动不再重复（fired 去重）|
| Redis 宕机 | 提醒功能降级，不影响秒杀主流程 |

---

## 6. 涉及修改的文件

| 文件 | 改动 |
|------|------|
| `SeckillController.java` | 新增 4 个端点 |
| `SeckillService.java` | 新增提醒注册/取消/查询/标记逻辑；修改 getList 过滤条件 |
| `SeckillDataInitializer.java` | refreshStock 中清理过期提醒 |
| `api/seckill.js` | 新增 remind/取消/pending/fired 4 个方法 |
| `views/SeckillList.vue` | 双态展示 + 提醒按钮 + 轮询 + Modal |
| `views/SeckillDetail.vue` | 可能增加"提醒我"入口（可选，后续迭代） |