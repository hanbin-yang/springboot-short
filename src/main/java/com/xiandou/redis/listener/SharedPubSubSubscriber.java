package com.xiandou.redis.listener;

import com.xiandou.redis.constant.RedisKeyConstant;
import io.lettuce.core.RedisConnectionStateListener;
import io.lettuce.core.api.StatefulConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 共享 Pub/Sub 订阅器 —— 参考 Redisson 设计。
 *
 * <p>所有锁/Latch 频道共享一条 PSUBSCRIBE 连接，不再每个等待线程创建独立订阅。
 * 当消息到达时，对应频道的所有等待线程被同时唤醒。</p>
 *
 * <p>内置自动重连：当连接因网络超时/防火墙/Redis 超时断开后，
 * 后台线程自动重建订阅（每次断开后等待 5 秒重试）。</p>
 */
public class SharedPubSubSubscriber implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SharedPubSubSubscriber.class);

    // 重连退避参数
    private static final long BACKOFF_BASE_MS = 100;
    private static final long BACKOFF_MAX_MS = 10_000;
    private static final int BACKOFF_CAP = 6; // 2^6 = 64, 100 * 64 = 6400 < 10000

    private final RedisConnectionFactory connectionFactory;
    private final ConcurrentHashMap<String, List<CompletableFuture<Void>>> pendingMap = new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean latchSignaled = new AtomicBoolean(false);
    private final CountDownLatch readyLatch = new CountDownLatch(1);
    private volatile boolean closed = false;
    private volatile RedisConnection connection;
    private Thread subscriberThread;
    private int reconnectAttempt = 0;

    public SharedPubSubSubscriber(RedisConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
    }

    // ==================== 重连退避算法 ====================

    /** 指数退避 + 随机 jitter */
    private static long backoffDelay(int attempt) {
        long base = Math.min(BACKOFF_BASE_MS * (1L << Math.min(attempt, BACKOFF_CAP)), BACKOFF_MAX_MS);
        // jitter ±20%
        double jitter = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        long delay = (long) (base * jitter);
        return Math.max(delay, BACKOFF_BASE_MS); // 不低于基值
    }

    /** 清理所有 pending future，让等待线程立即重试 */
    private void failPendingFutures() {
        pendingMap.forEach((channel, list) -> {
            List<CompletableFuture<Void>> copy = new ArrayList<>(list);
            list.clear();
            Exception ex = new RuntimeException("Redis PubSub 连接已断开，请重试");
            copy.forEach(f -> f.completeExceptionally(ex));
        });
    }

    /**
     * 等待频道消息（共享订阅，不会每次创建新连接）。
     *
     * @param channel   要订阅的频道
     * @param timeoutMs 超时毫秒（<=0 不等待）
     * @return true 收到消息，false 超时
     * @throws InterruptedException 等待被中断
     */
    public boolean await(String channel, long timeoutMs) throws InterruptedException {
        if (timeoutMs <= 0) {
            return false;
        }
        startSubscriberThread();
        // 等待订阅就绪（最多等 1 秒）
        readyLatch.await(1000, TimeUnit.MILLISECONDS);
        // 短暂等待确保 PSUBSCRIBE 命令已发送到 Redis 服务端
        Thread.sleep(50);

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

    /** 启动后台订阅线程（仅首次启动） */
    private void startSubscriberThread() {
        if (!started.get() && started.compareAndSet(false, true)) {
            subscriberThread = new Thread(this::runSubscriptionLoop, "shared-pubsub");
            subscriberThread.setDaemon(true);
            subscriberThread.start();
        }
    }

    /** 订阅循环：连接 → pSubscribe → 心跳保活 → 断开 → 退避重连 */
    private void runSubscriptionLoop() {
        while (!closed) {
            RedisConnection conn = null;
            try {
                conn = connectionFactory.getConnection();
                this.connection = conn;
                reconnectAttempt = 0; // 连接成功，重置重连计数
                log.info("SharedPubSubSubscriber 连接成功，准备订阅，模式={}", RedisKeyConstant.CHANNEL_PATTERN);

                // 标记就绪（仅首次，重连时不再 countDown）
                if (latchSignaled.compareAndSet(false, true)) {
                    readyLatch.countDown();
                }

                conn.pSubscribe((message, pattern) -> {
                    String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
                    List<CompletableFuture<Void>> futures = pendingMap.remove(channel);
                    if (futures != null) {
                        for (CompletableFuture<Void> f : futures) {
                            f.complete(null);
                        }
                    }
                }, RedisKeyConstant.CHANNEL_PATTERN.getBytes(StandardCharsets.UTF_8));

                // Lettuce 的 pSubscribe 不阻塞，注册连接状态监听器检测断连
                // 连接闪断后订阅会随旧连接丢失，ping() 无法感知，必须监听底层断开事件
                AtomicBoolean disconnected = new AtomicBoolean(false);
                try {
                    Object nativeConn = conn.getNativeConnection();
                    if (nativeConn instanceof StatefulConnection) {
                        ((StatefulConnection<?, ?>) nativeConn).addListener(
                            new RedisConnectionStateListener() {
                                public void onRedisDisconnected(StatefulConnection<?, ?> c) {
                                    if (!closed) {
                                        log.warn("SharedPubSubSubscriber 检测到底层连接断开");
                                        disconnected.set(true);
                                    }
                                }
                            }
                        );
                    }
                } catch (Exception ignored) {
                    // 兼容非 Lettuce 驱动，退化到仅用 ping 检测
                }

                // 心跳保活：等待监听器检测断连（TCP Keepalive 负责底层检测）
                // 不再需要 ping —— Keepalive 断开连接时，onRedisDisconnected 自动标记
                while (true) {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (disconnected.compareAndSet(true, false)) {
                        break; // 监听器检测到断连，退出重新订阅
                    }
                }
            } catch (Exception e) {
                if (!closed) {
                    log.warn("SharedPubSubSubscriber 异常，准备重连: {}", e.toString());
                }
            } finally {
                if (conn != null) {
                    try { conn.close(); } catch (Exception ignored) {}
                }
                this.connection = null;
            }

            if (!closed) {
                // 清理 pending future，让等待线程立即重试而非等到超时
                failPendingFutures();

                long delay = backoffDelay(reconnectAttempt++);
                log.warn("SharedPubSubSubscriber 连接断开，{}ms 后重连（第{}次）...", delay, reconnectAttempt);
                try { Thread.sleep(delay); } catch (InterruptedException ie) { break; }
            }
        }
    }

    @Override
    public void close() {
        closed = true;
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
}
