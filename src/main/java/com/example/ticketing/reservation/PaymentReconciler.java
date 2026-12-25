package com.example.ticketing.reservation;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import com.example.ticketing.payment.PaymentClient.PaymentStatusResponse;
import com.example.ticketing.payment.PaymentGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/**
 * 결제 결과 대사(reconciliation): 결과를 모르는 결제를 PG에 직접 물어 우리 DB와 맞춘다.
 *
 * 타임아웃은 "실패"가 아니라 "모름"이다. PG는 승인했는데 응답만 못 받았을 수 있다.
 * <ul>
 * <li>PG 승인 + 예매가 결제 대기 → 확정</li>
 * <li>PG 승인 + 예매가 취소됨 → PG 환불</li>
 * <li>PG에 결제가 없거나 이미 환불됨 → "결과 모름" 표시를 지운다 (그 뒤엔 자동 취소 대상이 된다)</li>
 * </ul>
 * PG 호출이 있으므로 @Transactional을 붙이지 않는다. DB 변경은 ReservationService의 짧은 트랜잭션이 한다.
 */
@Component
public class PaymentReconciler {

	private static final Logger log = LoggerFactory.getLogger(PaymentReconciler.class);

	private static final int BATCH_SIZE = 100;

	private final ReservationRepository reservationRepository;
	private final ReservationService reservationService;
	private final ReservationPaymentService reservationPaymentService;
	private final PaymentGateway paymentGateway;
	private final Duration grace;

	/** @param grace 지금 진행 중인 결제를 건드리지 않도록 기다리는 시간. PG 호출이 재시도까지 끝나는 시간보다 길어야 한다. */
	public PaymentReconciler(ReservationRepository reservationRepository, ReservationService reservationService,
			ReservationPaymentService reservationPaymentService, PaymentGateway paymentGateway,
			@Value("${ticketing.reservation.payment-reconciliation.grace:30s}") Duration grace) {
		this.reservationRepository = reservationRepository;
		this.reservationService = reservationService;
		this.reservationPaymentService = reservationPaymentService;
		this.paymentGateway = paymentGateway;
		this.grace = grace;
	}

	public void reconcile() {
		reconcileRequestedBefore(LocalDateTime.now().minus(grace));
	}

	void reconcileRequestedBefore(LocalDateTime cutoff) {
		List<Long> ids = reservationRepository.findUnresolvedPaymentIds(cutoff, Limit.of(BATCH_SIZE));
		for (Long id : ids) {
			try {
				reconcile(id, cutoff);
			}
			catch (ResourceAccessException | HttpServerErrorException e) {
				// PG가 죽어 있으면 나머지도 타임아웃만 기다리게 된다. 표시는 DB에 남아 있으니 다음 주기에 다시 한다.
				log.warn("결제 대사 중단: PG 통신 실패 → 다음 주기에 재시도 ({})", e.getMessage());
				return;
			}
			catch (RuntimeException e) {
				log.error("결제 대사 실패 reservationId={} → 다음 주기에 재시도", id, e);
			}
		}
	}

	private void reconcile(Long id, LocalDateTime cutoff) {
		Optional<PaymentStatusResponse> payment = paymentGateway.find(Reservation.orderIdOf(id));
		if (payment.isPresent() && payment.get().isApproved()) {
			boolean confirmed = reservationPaymentService.confirmOrRefund(id, payment.get().paymentKey()).isPresent();
			log.info("결제 대사: PG에서 승인된 결제 발견 → {} reservationId={}", confirmed ? "예매 확정" : "환불", id);
			if (confirmed) {
				return; // 확정하면서 표시도 지워졌다
			}
		}
		reservationService.clearPaymentRequest(id, cutoff);
	}

}
