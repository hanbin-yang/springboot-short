package com.xiandou.redis.listener;

import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisConnectionStateListener;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * SharedPubSubSubscriber 单元测试 —— 事件驱动重构。
 *
 * <p>覆盖场景：
 * <ul>
 *   <li>订阅启动后注册了连接状态监听器</li>
 *   <li>监听器触发 → pending future 被异常完成 → await 返回 false</li>
 *   <li>监听器触发 → 连接可用 → 立即重订阅（不退避）</li>
 *   <li>close() 释放 latch → 线程退出</li>
 *   <li>连接失败 → 退避重试直到成功</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class SharedPubSubSubscriberTest {

    @Mock
    private RedisConnectionFactory connectionFactory;

    @Mock
    private RedisConnection connection;

    @Mock
    private RedisChannelHandler<?, ?> nativeConnection;

    private SharedPubSubSubscriber subscriber;
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        doNothing().when(connection).pSubscribe(any(), any(byte[].class));
        when(connection.getNativeConnection()).thenReturn(nativeConnection);
        when(connectionFactory.getConnection()).thenReturn(connection);

        subscriber = new SharedPubSubSubscriber(connectionFactory);
        subscriber.probeInterval = 10; // 测试用：10ms 探测间隔
        executor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() throws Exception {
        subscriber.close();
        executor.shutdownNow();
        executor.awaitTermination(2, TimeUnit.SECONDS);
        Thread.interrupted();
    }

    /** 获取最新注册的监听器 */
    private RedisConnectionStateListener captureListener() throws Exception {
        ArgumentCaptor<RedisConnectionStateListener> captor =
                ArgumentCaptor.forClass(RedisConnectionStateListener.class);
        verify(nativeConnection, timeout(2000)).addListener(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("订阅启动后注册了连接状态监听器")
    void registersListenerOnSubscribe() throws Exception {
        executor.submit(() -> subscriber.await("ch", 2000));
        Thread.sleep(200);

        verify(nativeConnection, timeout(1000)).addListener(any(RedisConnectionStateListener.class));
        verify(connectionFactory, atLeastOnce()).getConnection();
        verify(connection, atLeastOnce()).pSubscribe(any(), any(byte[].class));
    }

    @Test
    @DisplayName("断连后 pending future 被异常 complete，await 返回 false")
    void disconnectFailsPendingFuture() throws Exception {
        Future<Boolean> awaitFuture = executor.submit(() -> subscriber.await("ch", 5000));
        Thread.sleep(200);

        RedisConnectionStateListener listener = captureListener();

        // 触发断连 → latch 释放 → pending future 被异常 complete
        listener.onRedisDisconnected(nativeConnection);

        Boolean result = awaitFuture.get(3000, TimeUnit.MILLISECONDS);
        assertFalse(result, "断连后 await 应返回 false");
    }

    @Test
    @DisplayName("断连后连接可用则立即重订阅（不退避）")
    void disconnectThenResubscribe() throws Exception {
        executor.submit(() -> subscriber.await("ch", 5000));
        Thread.sleep(200);
        RedisConnectionStateListener listener = captureListener();

        // 触发断连
        listener.onRedisDisconnected(nativeConnection);

        // 探测 ping 会成功（mock 默认返回 null），应直接重订阅
        Thread.sleep(500);
        // 验证 pSubscribe 被再次调用（重订阅）
        verify(connection, timeout(2000).atLeast(2)).pSubscribe(any(), any(byte[].class));
        // 验证 addListener 被再次调用（新监听器）
        verify(nativeConnection, timeout(2000).atLeast(2)).addListener(any(RedisConnectionStateListener.class));
    }

    @Test
    @DisplayName("close 释放 latch，线程退出")
    void closeReleasesLatch() throws Exception {
        executor.submit(() -> subscriber.await("ch", 5000));
        Thread.sleep(200);
        verify(connectionFactory, atLeastOnce()).getConnection();

        subscriber.close();

        // close 后不应再发起任何新连接
        Thread.sleep(500);
        verify(connectionFactory, atMost(1)).getConnection();
    }

    @Test
    @DisplayName("连接失败时退避重试直到成功")
    void connectWithBackoff() throws Exception {
        // 前两次失败，第三次成功
        when(connectionFactory.getConnection())
                .thenThrow(new RuntimeException("连接失败 #1"))
                .thenThrow(new RuntimeException("连接失败 #2"))
                .thenReturn(connection);

        executor.submit(() -> subscriber.await("ch", 2000));
        Thread.sleep(2000);

        // 验证三次 getConnection（失败2次 + 成功1次）
        verify(connectionFactory, atLeast(3)).getConnection();
        // 验证最终订阅成功
        verify(connection, timeout(1000).atLeastOnce()).pSubscribe(any(), any(byte[].class));
    }
}
