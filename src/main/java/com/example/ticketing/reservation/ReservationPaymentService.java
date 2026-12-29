package com.example.ticketing.reservation;

import java.util.Optional;

import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.common.TicketingMetrics;
import com.example.ticketing.payment.PaymentClient.ApproveResponse;
import com.example.ticketing.payment.PaymentClient.PgError;
import com.example.ticketing.payment.PaymentGateway;
import com.example.ticketing.reservation.ReservationDtos.PaymentResponse;
import com.example.ticketing.reservation.ReservationDtos.PaymentTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/**
 * 예매 결제/환불 흐름. 일부러 @Transactional을 붙이지 않는다.
 *
 * 외부 API(PG) 호출을 DB 트랜잭션 안에서 하면, PG가 느릴 때 DB 커넥션과 락을 그만큼 오래 붙잡는다.
 * 그래서 [트랜잭션1: 검증] → [PG 호출] → [트랜잭션2: 확정] 으로 나눈다.
 */
@Service
public class ReservationPaymentService {

	private static final Logger log = LoggerFactory.getLogger(ReservationPaymentService.class);

	private final ReservationService reservationService;
	private final PaymentGateway paymentGateway;
	private final TicketingMetrics metrics;

	public ReservationPaymentService(ReservationService reservationService, PaymentGateway paymentGateway,
			TicketingMetrics metrics) {
		this.reservationService = reservationService;
		this.paymentGateway = paymentGateway;
		this.metrics = metrics;
	}

	public PaymentResponse pay(Long reservationId, Long memberId, String paymentToken) {
		PaymentTarget target = reservationService.preparePayment(reservationId, memberId);
		return approve(reservationId, target, paymentToken, false);
	}

	public PaymentResponse confirmToss(Long id, Long memberId, String orderId, long amount, String key) {
		PaymentTarget target = reservationService.prepareToss(id, memberId, orderId, amount);
		return approve(id, target, key, true);
	}

	private PaymentResponse approve(Long reservationId, PaymentTarget target, String paymentToken, boolean toss) {
		ApproveResponse approved;
		try {
			approved = toss ? paymentGateway.confirmToss(target.orderId(), target.amount(), paymentToken)
					: paymentGateway.approve(target.orderId(), target.amount(), paymentToken);
			metrics.payment("approved");
		}
		catch (RuntimeException e) {
			BusinessException failure = toBusinessException(e);
			metrics.payment(failure.errorCode() == ErrorCode.PAYMENT_DECLINED ? "declined" : "unavailable");
			throw failure;
		}

		return confirmOrRefund(reservationId, approved.paymentKey())
			.orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE));
	}

	/**
	 * PG에서 승인된 결제를 예매에 반영한다. 결제하는 사이 예매가 취소됐으면 돈은 빠져나갔는데 예매는 없는 상태라
	 * 결제를 되돌린다(보상 처리). 환불까지 실패해도 "결과 모름" 표시가 남아 있어 PaymentReconciler가 다시 시도한다.
	 *
	 * @return 확정된 예매. 환불했으면 비어 있다.
	 */
	Optional<PaymentResponse> confirmOrRefund(Long reservationId, String paymentKey) {
		try {
			return Optional.of(reservationService.confirmPayment(reservationId, paymentKey));
		}
		catch (BusinessException e) {
			log.warn("결제 승인 후 예매 확정 실패 → PG 결제 취소 reservationId={}", reservationId);
			paymentGateway.cancel(reservationService.paymentTarget(reservationId).orderId(), paymentKey);
			return Optional.empty();
		}
	}

	/** true는 취소 완료, false는 DB에 환불 요청을 저장하고 대사로 넘긴 경우다. */
	public boolean cancel(Long reservationId, Long memberId) {
		boolean cancelled;
		do {
			String paymentKey = reservationService.findPaymentKeyToRefund(reservationId, memberId);
			if (paymentKey != null) {
				if (!reservationService.beginRefund(reservationId, memberId)) {
					return false;
				}
				try {
					paymentGateway.cancel(reservationService.paymentTarget(reservationId).orderId(), paymentKey);
				}
				catch (RuntimeException e) {
					log.warn("환불 결과 미확인, 대사에서 재확인 reservationId={}", reservationId, e);
					return false;
				}
			}
			// false = 위에서 확인한 뒤 결제가 확정됐다 → 다시 확인해서 환불부터 한다.
			// 결제 키는 한 번 정해지면 바뀌지 않으므로 많아야 두 번 돈다.
			cancelled = reservationService.cancel(reservationId, memberId, paymentKey);
		}
		while (!cancelled);
		return true;
	}

	/** 4xx = PG가 거절(재시도해도 같음), 그 외(타임아웃, 5xx, 연결 실패) = 통신 장애 */
	private BusinessException toBusinessException(RuntimeException e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof HttpClientErrorException clientError) {
				PgError error = clientError.getResponseBodyAs(PgError.class);
				String reason = (error != null) ? error.message() : clientError.getStatusText();
				return new BusinessException(ErrorCode.PAYMENT_DECLINED, "결제가 거절되었습니다: " + reason);
			}
		}
		log.error("PG 통신 실패", e);
		return new BusinessException(ErrorCode.PAYMENT_UNAVAILABLE);
	}

}
