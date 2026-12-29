package com.example.ticketing.reservation;

import java.time.LocalDateTime;

import com.example.ticketing.payment.PaymentGateway;
import com.example.ticketing.reservation.ReservationService.RefundTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 환불 요청 커밋 이후 어느 지점에서 중단돼도 PG 원장을 확인한 뒤 이어서 처리한다. */
@Component
@EnableScheduling
@ConditionalOnBooleanProperty(name = "ticketing.reservation.refund-reconciliation.enabled", matchIfMissing = true)
public class RefundReconciler {

	private static final Logger log = LoggerFactory.getLogger(RefundReconciler.class);

	private final ReservationRepository repository;
	private final ReservationService reservations;
	private final PaymentGateway gateway;

	public RefundReconciler(ReservationRepository repository, ReservationService reservations, PaymentGateway gateway) {
		this.repository = repository;
		this.reservations = reservations;
		this.gateway = gateway;
	}

	@Scheduled(fixedDelayString = "${ticketing.reservation.refund-reconciliation.interval:30s}")
	public void reconcile() {
		reconcileDueBefore(LocalDateTime.now());
	}

	void reconcileDueBefore(LocalDateTime cutoff) {
		for (Long id : repository.findDueRefundIds(cutoff, Limit.of(100))) {
			try {
				reservations.claimRefund(id).ifPresent(target -> reconcile(id, target));
			}
			catch (RuntimeException e) {
				log.error("환불 대사 실패, 재시도 예정 reservationId={}", id, e);
			}
		}
	}

	private void reconcile(Long id, RefundTarget target) {
		var order = reservations.paymentTarget(id);
		String orderId = order.orderId();
		var payment = gateway.find(orderId)
			.orElseThrow(() -> new IllegalStateException("PG에 결제 내역이 없습니다."));
		if (!orderId.equals(payment.orderId()) || !target.paymentKey().equals(payment.paymentKey())
				|| order.amount() != payment.amount()) {
			throw new IllegalStateException("PG 주문 번호 또는 결제 키가 일치하지 않습니다.");
		}
		if (payment.isApproved()) {
			gateway.cancel(orderId, target.paymentKey());
		}
		else if (!"CANCELLED".equals(payment.status())) {
			throw new IllegalStateException("PG 환불 상태를 확인할 수 없습니다.");
		}
		if (!reservations.cancel(id, target.memberId(), target.paymentKey())) {
			throw new IllegalStateException("대사 중 결제 키가 변경되었습니다.");
		}
		log.info("환불 대사 완료 reservationId={}", id);
	}

}
