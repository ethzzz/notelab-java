package com.notelab.common;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Redis 连接配置（与 DataSourceConfig 对齐，配置走 AppConfig 三级回退）。
 *
 * <p>默认连本机 127.0.0.1:6379，命令超时 1.5s，关闭启动期强制校验连接 ——
 * 即使本机开发未启动 Redis，应用也能正常启动，由业务缓存层 fail-open 回落 MySQL。
 */
@Configuration
public class RedisConfig {

    @Bean
    public LettuceConnectionFactory redisConnectionFactory() {
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration();
        standalone.setHostName(AppConfig.redisHost());
        standalone.setPort(AppConfig.redisPort());
        standalone.setDatabase(AppConfig.redisDb());
        String password = AppConfig.redisPassword();
        if (password != null && !password.isEmpty()) {
            standalone.setPassword(password);
        }

        LettuceClientConfiguration clientCfg = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(1500))
                .shutdownTimeout(Duration.ofMillis(500))
                .build();

        LettuceConnectionFactory factory = new LettuceConnectionFactory(standalone, clientCfg);
        factory.setValidateConnection(false);
        return factory;
    }

    @Bean
    public StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }
}
