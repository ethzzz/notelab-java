package com.notelab.common;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 开启 Spring Scheduling。
 * pm2 以 fork 单实例运行本服务，@Scheduled 不会多实例重复触发。
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
