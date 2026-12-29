package com.example.ticketing.reservation;

import java.time.LocalDateTime;
import java.util.UUID;

import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.performance.Seat;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;

@Entity
public class Reservation {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "seat_id")
	private Seat seat;

	@Column(nullable = false)
	private Long memberId;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private ReservationStatus status;

	@Column(nullable = false)
	private LocalDateTime reservedAt;

	/** 결제사(PG)가 돌려준 결제 식별자. 환불할 때 쓴다. */
	private String paymentKey;

	private String tossOrderId;

	private LocalDateTime paidAt;

	/** PG에 승인을 요청한 시각. 값이 남아 있으면 결제 결과를 아직 모른다는 뜻 (PaymentReconciler가 확인한다). */
	private LocalDateTime paymentRequestedAt;

	private int paymentRetryCount;

	private LocalDateTime paymentRetryAt;

	private LocalDateTime refundRetryAt;

	protected Reservation() {
	}

	/** 좌석을 먼저 잡아 두고(PENDING), 결제가 승인되면 CONFIRMED가 된다. */
	public Reservation(Seat seat, Long memberId) {
		this.seat = seat;
		this.memberId = memberId;
		this.status = ReservationStatus.PENDING;
		this.reservedAt = LocalDateTime.now();
	}

	public boolean isOwnedBy(Long memberId) {
		return this.memberId.equals(memberId);
	}

	public boolean isPending() {
		return status == ReservationStatus.PENDING;
	}

	/** PG에 보낼 주문 번호. 같은 예매는 항상 같은 값이라 결제 재시도 시 중복 결제 방지 키로도 쓴다. */
	public String orderId() {
		return tossOrderId != null ? tossOrderId : orderIdOf(id);
	}

	void openTossOrder() {
		if (tossOrderId == null) {
			tossOrderId = "penna-" + UUID.randomUUID();
		}
	}

	static String orderIdOf(Long reservationId) {
		return "R-" + reservationId;
	}

	/** PG를 부르기 직전에 남긴다. 그 뒤 타임아웃이 나거나 앱이 죽어도 "확인할 결제가 있다"는 사실은 DB에 남는다. */
	public void requestPayment() {
		if (!isPending()) {
			throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
		}
		this.paymentRequestedAt = LocalDateTime.now();
		resetPaymentRetry();
	}

	public void clearPaymentRequest() {
		this.paymentRequestedAt = null;
		resetPaymentRetry();
	}

	private void resetPaymentRetry() {
		paymentRetryCount = 0;
		paymentRetryAt = null;
	}

	/** 호출 전 다음 시각을 저장한다. 성공하면 지우고, 실패하거나 프로세스가 종료되면 그대로 재시도한다. */
	LocalDateTime schedulePaymentRetry(LocalDateTime now) {
		long minutes = Math.min(60, 1L << Math.min(paymentRetryCount, 6));
		paymentRetryCount++;
		paymentRetryAt = now.plusMinutes(minutes).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
		return paymentRetryAt;
	}

	boolean ownsPaymentRetry(LocalDateTime retryAt) {
		return retryAt.equals(paymentRetryAt);
	}

	public boolean isPaidWith(String paymentKey) {
		return status == ReservationStatus.CONFIRMED && paymentKey.equals(this.paymentKey);
	}

	public void confirmPayment(String paymentKey) {
		if (!isPending()) {
			throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
		}
		this.status = ReservationStatus.CONFIRMED;
		this.paymentKey = paymentKey;
		this.paidAt = LocalDateTime.now();
		clearPaymentRequest();
	}

	void requestRefund(LocalDateTime retryAt) {
		if (status != ReservationStatus.CONFIRMED || paymentKey == null) {
			throw new IllegalStateException("확정된 결제만 환불할 수 있습니다.");
		}
		status = ReservationStatus.REFUND_PENDING;
		refundRetryAt = retryAt;
	}

	void deferRefund(LocalDateTime retryAt) {
		if (status != ReservationStatus.REFUND_PENDING) {
			throw new IllegalStateException("환불 대기 상태가 아닙니다.");
		}
		refundRetryAt = retryAt;
	}

	public void cancel() {
		if (status == ReservationStatus.CANCELLED) {
			throw new BusinessException(ErrorCode.RESERVATION_ALREADY_CANCELLED);
		}
		if (status == ReservationStatus.CONFIRMED) {
			throw new IllegalStateException("환불 요청이 필요합니다.");
		}
		this.status = ReservationStatus.CANCELLED;
		refundRetryAt = null;
		seat.release();
	}

	public Long getId() {
		return id;
	}

	public Seat getSeat() {
		return seat;
	}

	public Long getMemberId() {
		return memberId;
	}

	public ReservationStatus getStatus() {
		return status;
	}

	public LocalDateTime getReservedAt() {
		return reservedAt;
	}

	public String getPaymentKey() {
		return paymentKey;
	}

	public LocalDateTime getPaymentRequestedAt() {
		return paymentRequestedAt;
	}

	public LocalDateTime getPaidAt() {
		return paidAt;
	}

}
