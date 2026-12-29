package com.example.ticketing.reservation;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.function.LongSupplier;

import com.example.ticketing.reservation.ReservationRepository.ExpiryCandidate;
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

	private final ReservationRepository reservationRepository;
	private final ReservationService reservationService;
	private final Duration paymentTimeout;
	private final int batchSize;
	private final int maxBatches;
	private final long maxRunNanos;

	public ReservationExpirer(ReservationRepository reservationRepository, ReservationService reservationService,
			@Value("${ticketing.reservation.payment-timeout:10m}") Duration paymentTimeout,
			@Value("${ticketing.reservation.expiry.batch-size:100}") int batchSize,
			@Value("${ticketing.reservation.expiry.max-batches:10}") int maxBatches,
			@Value("${ticketing.reservation.expiry.max-run-time:20s}") Duration maxRunTime) {
		if (batchSize <= 0 || maxBatches <= 0 || !maxRunTime.isPositive()) {
			throw new IllegalArgumentException("만료 배치 크기, 최대 배치 수와 실행 시간은 양수여야 합니다.");
		}
		this.batchSize = batchSize;
		this.maxBatches = maxBatches;
		this.maxRunNanos = maxRunTime.toNanos();
		this.reservationRepository = reservationRepository;
		this.reservationService = reservationService;
		this.paymentTimeout = paymentTimeout;
	}

	/** @return 이번에 취소한 개수 */
	public int cancelOverdue() {
		return cancelReservedBefore(LocalDateTime.now().minus(paymentTimeout));
	}

	int cancelReservedBefore(LocalDateTime cutoff) {
		return cancelReservedBefore(cutoff, System::nanoTime);
	}

	int cancelReservedBefore(LocalDateTime cutoff, LongSupplier nanoTime) {
		long started = nanoTime.getAsLong();
		LocalDateTime afterTime = cutoff;
		long afterId = 0;
		int cancelled = 0;
		int scanned = 0;
		for (int batch = 0; batch < maxBatches && nanoTime.getAsLong() - started < maxRunNanos; batch++) {
			var candidates = reservationRepository.findOverdue(cutoff, afterTime, afterId, Limit.of(batchSize));
			for (ExpiryCandidate candidate : candidates) {
				// 이미 시작한 트랜잭션은 끝내되 시간 예산을 넘으면 새 작업을 시작하지 않는다.
				if (nanoTime.getAsLong() - started >= maxRunNanos) {
					break;
				}
				scanned++;
				try {
					if (reservationService.expire(candidate.getId(), cutoff)) {
						cancelled++;
					}
				}
				catch (RuntimeException e) {
					log.error("결제 시간 초과 예매 취소 실패 reservationId={} → 다음 주기에 재시도", candidate.getId(), e);
				}
			}
			if (candidates.size() < batchSize) {
				break;
			}
			// 첫 배치가 모두 잠겨 있거나 실패해도 다음 배치로 전진한다.
			ExpiryCandidate last = candidates.getLast();
			afterTime = last.getReservedAt();
			afterId = last.getId();
		}
		if (scanned > 0) {
			log.info("결제 시간 초과 예매 확인 {}건, 자동 취소 {}건", scanned, cancelled);
		}
		return cancelled;
	}

}
