package com.xiandou.redis.listener;

import com.xiandou.redis.constant.RedisKeyConstant;
import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisConnectionStateListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 共享 Pub/Sub 订阅器 —— 参考 Redisson ConnectionWatchdog 设计。
 *
 * <p>所有锁/Latch 频道共享一条 PSUBSCRIBE 连接，不再每个等待线程创建独立订阅。
 * 当消息到达时，对应频道的所有等待线程被同时唤醒。</p>
 *
 * <p>断连恢复采用事件驱动模型（而非心跳轮询）：
 * <ul>
 *   <li>RedisConnectionStateListener 监听底层连接断开事件</li>
 *   <li>断连后在原地持续探测（ping），恢复后立即重订阅</li>
 *   <li>探测失败时使用指数退避 + jitter</li>
 * </ul></p>
 */
public class SharedPubSubSubscriber implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SharedPubSubSubscriber.class);

    // 退避参数
    private static final long BACKOFF_BASE_MS = 100;
    private static final long BACKOFF_MAX_MS = 10_000;
    private static final int BACKOFF_CAP = 6;

    /** 断连后的探测间隔 */
    static final long PROBE_INTERVAL_MS = 1000;
    /** 断连后快速探测次数，超限仍未恢复则退避重连 */
    private static final int MAX_FAST_PROBES = 10;

    private final RedisConnectionFactory connectionFactory;
    private final ConcurrentHashMap<String, List<CompletableFuture<Void>>> pendingMap = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean latchSignaled = new AtomicBoolean(false);
    private final CountDownLatch readyLatch = new CountDownLatch(1);

    /** 断连 latch：订阅线程在此等待，监听器或 close() 释放 */
    private volatile CountDownLatch disconnectLatch = new CountDownLatch(1);
    private volatile boolean closed = false;
    private volatile RedisConnection connection;
    private Thread subscriberThread;

    /** 连续失败次数（用于退避，连接成功时归零） */
    private int consecutiveFailures = 0;
    /** 总重连次数（仅日志） */
    private int totalReconnectCount = 0;
    /** 探测间隔，测试时可缩短 */
    long probeInterval = PROBE_INTERVAL_MS;

    public SharedPubSubSubscriber(RedisConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
    }

    // ==================== 退避算法 ====================

    private static long backoffDelay(int attempt) {
        long base = Math.min(BACKOFF_BASE_MS * (1L << Math.min(attempt, BACKOFF_CAP)), BACKOFF_MAX_MS);
        double jitter = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        return Math.max((long) (base * jitter), BACKOFF_BASE_MS);
    }

    private void failPendingFutures() {
        pendingMap.forEach((channel, list) -> {
            List<CompletableFuture<Void>> copy = new ArrayList<>(list);
            list.clear();
            Exception ex = new RuntimeException("Redis PubSub 连接已断开，请重试");
            copy.forEach(f -> f.completeExceptionally(ex));
        });
    }

    // ==================== 公开 API ====================

    /**
     * 等待频道消息（共享订阅，不会每次创建新连接）。
     *
     * @param channel   要订阅的频道
     * @param timeoutMs 超时毫秒（<=0 不等待）
     * @return true 收到消息，false 超时
     * @throws InterruptedException 等待被中断
     */
    public boolean await(String channel, long timeoutMs) throws InterruptedException {
        if (timeoutMs <= 0) return false;

        startSubscriberThread();
        readyLatch.await(1000, TimeUnit.MILLISECONDS);
        Thread.sleep(50); // 确保 PSUBSCRIBE 命令已发送

        CompletableFuture<Void> future = new CompletableFuture<>();
        pendingMap.compute(channel, (k, list) -> {
            if (list == null) list = new CopyOnWriteArrayList<>();
            list.add(future);
            return list;
        });

        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException e) {
            log.warn("PubSub await 异常 channel={}", channel, e);
            return false;
        } finally {
            pendingMap.computeIfPresent(channel, (k, list) -> {
                list.remove(future);
                return list.isEmpty() ? null : list;
            });
        }
    }

    @Override
    public void close() {
        closed = true;
        disconnectLatch.countDown();
        RedisConnection conn = this.connection;
        if (conn != null) {
            try { conn.close(); } catch (Exception ignored) {}
            this.connection = null;
        }
        if (subscriberThread != null) {
            subscriberThread.interrupt();
        }
        log.info("SharedPubSubSubscriber 已关闭");
    }

    // ==================== 订阅线程 ====================

    private void startSubscriberThread() {
        if (!started.get() && started.compareAndSet(false, true)) {
            subscriberThread = new Thread(this::runSubscriptionLoop, "shared-pubsub");
            subscriberThread.setDaemon(true);
            subscriberThread.start();
        }
    }

    /**
     * 订阅循环 — 参考 Redisson ConnectionWatchdog 设计。
     *
     * <p>三个阶段：</p>
     * <ol>
     *   <li><b>连接</b> — 建立 Redis 连接，失败时指数退避重试</li>
     *   <li><b>等待</b> — 阻塞在 disconnectLatch 上，事件驱动</li>
     *   <li><b>恢复</b> — 断连后持续探测，恢复则立即重订阅，失败则退回连接阶段</li>
     * </ol>
     */
    private void runSubscriptionLoop() {
        while (!closed) {
            // 阶段一：连接（失败则退避重试，直到成功或关闭）
            if (!connectWithRetry()) break;

            // 阶段二：订阅 + 注册断连监听器
            subscribeAndListen();

            // 阶段三：等待断连（事件驱动，无心跳轮询）
            handleDisconnect();
        }
    }

    /**
     * 连接 Redis（退避重试直到成功或 closed）。
     * @return true 连接成功，false 已关闭
     */
    private boolean connectWithRetry() {
        while (!closed) {
            try {
                connection = connectionFactory.getConnection();
                consecutiveFailures = 0;
                log.info("SharedPubSubSubscriber 连接成功，模式={}", RedisKeyConstant.CHANNEL_PATTERN);
                return true;
            } catch (Exception e) {
                if (closed) return false;
                long delay = backoffDelay(consecutiveFailures++);
                log.warn("SharedPubSubSubscriber 连接失败，{}ms 后重试: {}", delay, e.toString());
                sleep(delay);
            }
        }
        return false;
    }

    /** 订阅 + 标记就绪 + 注册断连监听器 */
    private void subscribeAndListen() {
        // 标记就绪（仅首次）
        if (latchSignaled.compareAndSet(false, true)) {
            readyLatch.countDown();
        }

        connection.pSubscribe((message, pattern) -> {
            String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
            List<CompletableFuture<Void>> futures = pendingMap.remove(channel);
            if (futures != null) {
                futures.forEach(f -> f.complete(null));
            }
        }, RedisKeyConstant.CHANNEL_PATTERN.getBytes(StandardCharsets.UTF_8));

        registerDisconnectListener();
    }

    /** 注册 Lettuce 连接状态监听器，断连时释放 latch */
    private void registerDisconnectListener() {
        try {
            Object nativeConn = connection.getNativeConnection();
            if (nativeConn instanceof RedisChannelHandler) {
                // 每次注册前创建新 latch，确保监听器持有最新实例
                disconnectLatch = new CountDownLatch(1);
                ((RedisChannelHandler<?, ?>) nativeConn).addListener(
                    new RedisConnectionStateListener() {
                        public void onRedisDisconnected(RedisChannelHandler<?, ?> c) {
                            log.warn("SharedPubSubSubscriber 检测到底层连接断开");
                            disconnectLatch.countDown();
                        }
                    }
                );
            }
        } catch (Exception ignored) {
        }
    }

    // ==================== 断连恢复 ====================

    /**
     * 阻塞等待断连事件，然后尝试恢复。
     *
     * <p>恢复策略（参考 Redisson ConnectionWatchdog）：
     * <ol>
     *   <li>断连后先快速探测（ping），连接恢复则立即重订阅</li>
     *   <li>超过探测次数仍未恢复，退避重连（外层 connectWithRetry）</li>
     * </ol></p>
     */
    private void handleDisconnect() {
        try {
            disconnectLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        if (closed) return;

        // 断连了，清理 pending future，让等待线程立即重试
        failPendingFutures();
        totalReconnectCount++;

        // 阶段三-A：快速探测 ping，看连接是否已自动恢复
        for (int i = 0; i < MAX_FAST_PROBES; i++) {
            if (closed) return;
            try {
                sleep(probeInterval);
                connection.ping(); // 通了则继续，抛异常则重试
                // 连接恢复了！立即重订阅（无需退避，类似 Redissson 的 channelActive 恢复）
                consecutiveFailures = 0;
                log.info("SharedPubSubSubscriber 连接已恢复，立即重订阅（累计第{}次）", totalReconnectCount);
                subscribeAndListen();
                return; // 恢复成功，回到 handleDisconnect 继续等待
            } catch (Exception ignored) {
                // 还没恢复，继续探测
            }
        }

        // 阶段三-B：快速探测失败，退避重连
        if (closed) return;
        closeConnection();
        long delay = backoffDelay(consecutiveFailures++);
        log.warn("SharedPubSubSubscriber 退避重连，{}ms 后重试（累计第{}次，连续第{}次）...",
                delay, totalReconnectCount, consecutiveFailures);
        sleep(delay);
        // 返回后外层循环进入 connectWithRetry
    }

    private void closeConnection() {
        RedisConnection conn = this.connection;
        if (conn != null) {
            try { conn.close(); } catch (Exception ignored) {}
            this.connection = null;
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
