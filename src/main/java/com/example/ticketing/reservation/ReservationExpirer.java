package com.example.ticketing.reservation;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;

/**
 * 결제하지 않고 시간이 지난 예매(PENDING)를 취소하고 좌석을 돌려준다.
 *
 * 여기에는 일부러 @Transactional을 붙이지 않는다. 대상 id만 먼저 뽑고, 취소는 한 건씩 별도 트랜잭션
 * (ReservationService#expire)으로 처리한다. 한 건이 실패해도 나머지는 그대로 취소되고, 락도 짧게 잡는다.
 */
@Component
public class ReservationExpirer {

	private static final Logger log = LoggerFactory.getLogger(ReservationExpirer.class);

	private static final int BATCH_SIZE = 100;

	private final ReservationRepository reservationRepository;
	private final ReservationService reservationService;
	private final Duration paymentTimeout;

	public ReservationExpirer(ReservationRepository reservationRepository, ReservationService reservationService,
			@Value("${ticketing.reservation.payment-timeout:10m}") Duration paymentTimeout) {
		this.reservationRepository = reservationRepository;
		this.reservationService = reservationService;
		this.paymentTimeout = paymentTimeout;
	}

	/** @return 이번에 취소한 개수 */
	public int cancelOverdue() {
		return cancelReservedBefore(LocalDateTime.now().minus(paymentTimeout));
	}

	int cancelReservedBefore(LocalDateTime cutoff) {
		List<Long> overdueIds = reservationRepository.findOverdueIds(cutoff, Limit.of(BATCH_SIZE));
		int cancelled = 0;
		for (Long id : overdueIds) {
			try {
				if (reservationService.expire(id, cutoff)) {
					cancelled++;
				}
			}
			catch (RuntimeException e) {
				log.error("결제 시간 초과 예매 취소 실패 reservationId={} → 다음 주기에 재시도", id, e);
			}
		}
		if (cancelled > 0) {
			log.info("결제 시간 초과로 예매 {}건 자동 취소", cancelled);
		}
		return cancelled;
	}

}
