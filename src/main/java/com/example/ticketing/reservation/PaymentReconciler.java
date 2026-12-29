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

	/** 이만큼 연달아 실패하면 PG가 죽은 것으로 보고 이번 주기를 멈춘다. 계속해 봐야 나머지도 타임아웃만 기다린다. */
	private static final int MAX_FAILURES_IN_A_ROW = 3;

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
		LocalDateTime scanTime = LocalDateTime.now();
		List<Long> ids = reservationRepository.findUnresolvedPaymentIds(cutoff, scanTime, BATCH_SIZE);

		int failuresInARow = 0;
		for (Long id : ids) {
			try {
				Optional<LocalDateTime> retryAt = reservationService.claimPayment(id, cutoff, scanTime);
				if (retryAt.isEmpty()) {
					continue;
				}
				reconcile(id, retryAt.get());
				failuresInARow = 0;
			}
			catch (ResourceAccessException | HttpServerErrorException e) {
				log.warn("결제 대사 실패: PG 통신 실패 reservationId={} ({})", id, e.getMessage());
				if (++failuresInARow == MAX_FAILURES_IN_A_ROW) {
					log.warn("PG 통신이 {}번 연달아 실패해서 이번 결제 대사는 중단", failuresInARow);
					return;
				}
			}
			catch (RuntimeException e) {
				failuresInARow = 0;
				log.error("결제 대사 실패 reservationId={}", id, e);
			}
		}
	}

	private void reconcile(Long id, LocalDateTime retryAt) {
		var target = reservationService.paymentTarget(id);
		Optional<PaymentStatusResponse> payment = paymentGateway.find(target.orderId());
		if (payment.isPresent() && (!target.orderId().equals(payment.get().orderId())
				|| payment.get().amount() != target.amount())) {
			throw new IllegalStateException("PG 주문 번호 또는 금액 불일치");
		}
		if (payment.isPresent() && payment.get().isApproved()) {
			boolean confirmed = reservationPaymentService.confirmOrRefund(id, payment.get().paymentKey()).isPresent();
			log.info("결제 대사: PG에서 승인된 결제 발견 → {} reservationId={}", confirmed ? "예매 확정" : "환불", id);
			if (confirmed) {
				return; // 확정하면서 표시도 지워졌다
			}
		}
		reservationService.clearPaymentRequest(id, retryAt);
	}

}
