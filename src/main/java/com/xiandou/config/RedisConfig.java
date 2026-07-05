package com.xiandou.config;

import io.lettuce.core.SocketOptions;
import io.lettuce.core.cluster.ClusterClientOptions;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redis 客户端配置 —— 开启 TCP Keepalive 以检测半开连接。
 *
 * <p>对应缺陷：ping() 无法可靠检测 half-open TCP 连接。
 * TCP Keepalive 让内核层检测死连接，配合心跳 ping 双重保障。</p>
 */
@Configuration
public class RedisConfig {

    @Bean
    public LettuceClientConfigurationBuilderCustomizer keepAliveCustomizer() {
        return builder -> {
            SocketOptions socketOptions = SocketOptions.builder()
                    .keepAlive(true)          // 开启 TCP Keepalive
                    .build();
            builder.clientOptions(ClusterClientOptions.builder()
                    .socketOptions(socketOptions)
                    .build());
        };
    }
}
