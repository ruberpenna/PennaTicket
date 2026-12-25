package com.example.ticketing.config;

import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;

/**
 * 주기 작업(@Scheduled)이 서로를 기다리지 않게 작업마다 스레드를 하나씩 준다.
 *
 * 가상 스레드를 켜면 Spring Boot는 SimpleAsyncTaskScheduler를 만드는데, 이 스케줄러는 fixedDelay 작업을 모두
 * 스레드 하나에서 차례로 실행한다. 그러면 결제 대사가 느린 PG를 기다리는 몇 분 동안 알림(Outbox 릴레이)과
 * 예매 자동 취소까지 멈춘다.
 */
@Configuration(proxyBeanMethods = false)
public class SchedulingConfig {

	/** Outbox 릴레이, 예매 자동 취소, 결제 대사. 주기 작업을 추가하면 함께 늘린다. */
	private static final int JOB_COUNT = 3;

	/**
	 * 반환 타입을 ThreadPoolTaskScheduler로 적으면 안 된다. 그 타입은 Executor이기도 해서, Spring Boot가
	 * "실행기가 이미 있다"고 보고 applicationTaskExecutor(@Async가 쓰는 가상 스레드 실행기)를 만들지 않는다.
	 */
	@Bean
	TaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder) {
		return builder.poolSize(JOB_COUNT).build();
	}

}
