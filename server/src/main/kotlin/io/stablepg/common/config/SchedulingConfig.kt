package io.stablepg.common.config

import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/** @Scheduled 작업(outbox 릴레이, 블록 스캐너)을 켠다. 각 작업은 자기 설정으로 꺼질 수 있다. */
@Configuration
@EnableScheduling
class SchedulingConfig
