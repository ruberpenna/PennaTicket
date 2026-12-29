package com.example.ticketing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.ticketing.outbox.OutboxRelay;
import com.example.ticketing.reservation.PaymentReconciler;
import com.example.ticketing.reservation.ReservationExpirer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;

/**
 * 주기 작업(Outbox 릴레이, 예매 자동 취소, 결제 대사)이 서로를 기다리게 하지 않는지 확인한다.
 * 스케줄러 설정은 실제 앱 그대로 쓰고, 작업 내용만 "횟수를 세고, 시키면 멈춰 있는 것"으로 바꾼다 (DB는 건드리지 않는다).
 */
@SpringBootTest(properties = { "ticketing.outbox.relay.enabled=true", "ticketing.outbox.relay.interval=20ms",
		"ticketing.reservation.expiry.enabled=true", "ticketing.reservation.expiry.interval=20ms",
		"ticketing.reservation.payment-reconciliation.enabled=true",
		"ticketing.reservation.payment-reconciliation.interval=20ms",
		"spring.kafka.listener.auto-startup=false", "spring.datasource.hikari.maximum-pool-size=2" })
@ActiveProfiles("test")
@DirtiesContext // 다른 테스트가 도는 동안 주기 작업이 계속 돌지 않게 바로 닫는다
class ScheduledJobsTest {

	private static final Job RELAY = new Job();

	private static final Job EXPIRY = new Job();

	private static final Job RECONCILIATION = new Job();

	@TestBean
	OutboxRelay outboxRelay;

	@TestBean
	ReservationExpirer reservationExpirer;

	@TestBean
	PaymentReconciler paymentReconciler;

	static OutboxRelay outboxRelay() {
		return new OutboxRelay(null, null, null) {
			@Override
			public int publishPending() {
				RELAY.run();
				return 0;
			}
		};
	}

	static ReservationExpirer reservationExpirer() {
		return new ReservationExpirer(null, null, null, 100, 10, Duration.ofSeconds(20)) {
			@Override
			public int cancelOverdue() {
				EXPIRY.run();
				return 0;
			}
		};
	}

	static PaymentReconciler paymentReconciler() {
		return new PaymentReconciler(null, null, null, null, Duration.ZERO) {
			@Override
			public void reconcile() {
				RECONCILIATION.run();
			}
		};
	}

	@AfterEach
	void 멈춘_작업을_다시_돌린다() {
		RELAY.resume();
		RECONCILIATION.resume();
	}

	@Test
	void 결제_대사가_느린_PG를_기다리는_동안에도_알림과_자동_취소는_계속된다() throws InterruptedException {
		RECONCILIATION.hang();

		assertThat(RELAY.keepsRunning()).as("Outbox 릴레이").isTrue();
		assertThat(EXPIRY.keepsRunning()).as("예매 자동 취소").isTrue();
	}

	@Test
	void PG와_Kafka가_모두_응답하지_않아도_자동_취소는_계속된다() throws InterruptedException {
		RECONCILIATION.hang();
		RELAY.hang();

		assertThat(EXPIRY.keepsRunning()).isTrue();
	}

	@Test
	void 비동기_작업용_실행기는_스케줄러와_따로_있다(@Autowired ApplicationContext context) {
		assertThat(context.containsBean("applicationTaskExecutor")).isTrue();
	}

	private static final class Job {

		private final AtomicInteger runs = new AtomicInteger();

		private volatile CountDownLatch stopped = new CountDownLatch(1);

		private volatile CountDownLatch gate = new CountDownLatch(0);

		void run() {
			runs.incrementAndGet();
			CountDownLatch current = gate;
			if (current.getCount() == 0) {
				return;
			}
			stopped.countDown();
			try {
				current.await();
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		/** 응답 없는 외부 시스템을 기다리듯 멈춘다. 실제로 멈춘 뒤에 돌아온다. */
		void hang() throws InterruptedException {
			stopped = new CountDownLatch(1);
			gate = new CountDownLatch(1);
			assertThat(stopped.await(5, TimeUnit.SECONDS)).as("작업이 시작되어 멈춰 있어야 한다").isTrue();
		}

		void resume() {
			gate.countDown();
		}

		/** 5초 안에 세 번 더 도는지 (주기는 20ms) */
		boolean keepsRunning() throws InterruptedException {
			int target = runs.get() + 3;
			for (int i = 0; i < 100 && runs.get() < target; i++) {
				Thread.sleep(50);
			}
			return runs.get() >= target;
		}

	}

}
