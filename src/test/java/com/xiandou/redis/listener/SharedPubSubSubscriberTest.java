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
 * SharedPubSubSubscriber 单元测试 —— 验证保活机制正确性。
 *
 * <p>覆盖场景：
 * <ul>
 *   <li>订阅启动后注册了连接状态监听器</li>
 *   <li>连接断开时触发监听器，线程重新连接</li>
 *   <li>连接断开时 pending future 被异常完成，await 返回 false</li>
 *   <li>close() 正确清理并停止线程</li>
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
        // pSubscribe 是 void 方法
        doNothing().when(connection).pSubscribe(any(), any(byte[].class));
        // getNativeConnection 返回 mock（通过 instanceof RedisChannelHandler 检测）
        when(connection.getNativeConnection()).thenReturn(nativeConnection);
        // getConnection 默认返回同一个 connection mock
        when(connectionFactory.getConnection()).thenReturn(connection);

        subscriber = new SharedPubSubSubscriber(connectionFactory);
        subscriber.heartbeatInterval = 100; // 测试用：100ms 心跳，避免等 5 秒
        executor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() throws Exception {
        subscriber.close();
        executor.shutdownNow();
        executor.awaitTermination(2, TimeUnit.SECONDS);
        // 清除可能的中断标志
        Thread.interrupted();
    }

    @Test
    @DisplayName("订阅启动后注册了连接状态监听器")
    void subscriberRegistersConnectionStateListener() throws Exception {
        // 启动订阅（await 触发后台线程启动）
        Future<Boolean> future = executor.submit(() -> subscriber.await("test:ch", 2000));
        Thread.sleep(300);

        // 验证：addListener 被调用，且参数是 RedisConnectionStateListener
        verify(nativeConnection, timeout(1000)).addListener(any(RedisConnectionStateListener.class));
        // 验证连接已建立
        verify(connectionFactory, atLeastOnce()).getConnection();
        // 验证 pSubscribe 已注册
        verify(connection, atLeastOnce()).pSubscribe(any(), any(byte[].class));

        // 等待 await 超时返回
        future.get(3000, TimeUnit.MILLISECONDS);
    }

    @Test
    @DisplayName("连接断开后触发重新连接")
    void disconnectTriggersReconnect() throws Exception {
        // 准备第二个连接 mock（重连时使用）
        RedisConnection connection2 = mock(RedisConnection.class);
        doNothing().when(connection2).pSubscribe(any(), any(byte[].class));
        when(connection2.getNativeConnection()).thenReturn(nativeConnection);
        // 首次返回 connection1，重连返回 connection2
        when(connectionFactory.getConnection()).thenReturn(connection, connection2);

        // 启动订阅
        executor.submit(() -> subscriber.await("test:ch", 3000));
        Thread.sleep(300);

        // 获取已注册的监听器
        ArgumentCaptor<RedisConnectionStateListener> captor =
                ArgumentCaptor.forClass(RedisConnectionStateListener.class);
        verify(nativeConnection, timeout(1000)).addListener(captor.capture());
        RedisConnectionStateListener listener = captor.getValue();
        assertNotNull(listener);

        // 模拟连接断开 → 监听器触发
        listener.onRedisDisconnected(nativeConnection);

        // 等待重连（退避 ~100ms + 处理时间）
        Thread.sleep(1500);

        // 验证：getConnection 被再次调用（建立新连接）
        verify(connectionFactory, atLeast(2)).getConnection();
        // 验证：新连接也注册了 pSubscribe（订阅恢复）
        verify(connection2, timeout(1000)).pSubscribe(any(), any(byte[].class));
    }

    @Test
    @DisplayName("连接断开后 pending future 被异常 complete，await 返回 false")
    void disconnectFailsPendingFuture() throws Exception {
        // 启动订阅
        Future<Boolean> awaitFuture = executor.submit(() -> subscriber.await("test:ch", 5000));
        Thread.sleep(300);

        // 获取监听器
        ArgumentCaptor<RedisConnectionStateListener> captor =
                ArgumentCaptor.forClass(RedisConnectionStateListener.class);
        verify(nativeConnection, timeout(1000)).addListener(captor.capture());
        RedisConnectionStateListener listener = captor.getValue();

        // 模拟连接断开
        listener.onRedisDisconnected(nativeConnection);

        // await 应该因为 future 被异常 complete 而提前返回 false
        Boolean result = awaitFuture.get(3000, TimeUnit.MILLISECONDS);
        assertNotNull(result);
        assertFalse(result, "断连后 await 应返回 false");
    }

    @Test
    @DisplayName("close 后线程停止，不再尝试重连")
    void closeStopsReconnection() throws Exception {
        AtomicBoolean connected = new AtomicBoolean(true);
        when(connectionFactory.getConnection()).thenAnswer(invocation -> {
            if (!connected.get()) throw new RuntimeException("连接已关闭");
            return connection;
        });

        // 启动订阅
        executor.submit(() -> subscriber.await("test:ch", 3000));
        Thread.sleep(300);
        verify(connectionFactory, atLeastOnce()).getConnection();

        // 关闭订阅器
        subscriber.close();
        connected.set(false);
        Thread.sleep(200);

        // 验证：close 后没有再建立新连接
        long callCount = mockingDetails(connectionFactory).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("getConnection"))
                .count();
        // 只有关闭前建立的那一次（或加上重连，但 close 后不应有）
        // 这里主要验证 close 后线程不再发起新连接，而不是验证精确计数
        Thread.sleep(2000);
        long callCountAfter = mockingDetails(connectionFactory).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("getConnection"))
                .count();
        // 2 秒内不应再有新的 getConnection 调用
        assertEquals(callCount, callCountAfter, "close 后不应再发起新连接");
    }
}
