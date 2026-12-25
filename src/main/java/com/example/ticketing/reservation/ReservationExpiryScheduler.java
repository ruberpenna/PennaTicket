package com.example.ticketing.reservation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 주기적으로 결제 시간이 지난 예매를 정리한다. fixedDelay라서 앞의 작업이 끝난 뒤에 다음 주기를 센다.
 * 앱이 꺼져 있던 동안 시간이 지난 예매는 다음에 켜질 때 바로 취소된다 (기준이 DB의 reserved_at이라서).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnBooleanProperty(name = "ticketing.reservation.expiry.enabled", matchIfMissing = true)
class ReservationExpiryScheduler {

	private final ReservationExpirer reservationExpirer;

	ReservationExpiryScheduler(ReservationExpirer reservationExpirer) {
		this.reservationExpirer = reservationExpirer;
	}

	@Scheduled(fixedDelayString = "${ticketing.reservation.expiry.interval:30s}")
	void cancelOverdue() {
		reservationExpirer.cancelOverdue();
	}

}
