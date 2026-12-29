package com.example.ticketing.reservation;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.common.PageResponse;
import com.example.ticketing.common.TicketingMetrics;
import com.example.ticketing.payment.TossPayments;
import com.example.ticketing.reservation.ReservationDtos.GradeSalesResponse;
import com.example.ticketing.reservation.ReservationDtos.MyReservationResponse;
import com.example.ticketing.reservation.ReservationDtos.PaymentResponse;
import com.example.ticketing.reservation.ReservationDtos.PaymentTarget;
import com.example.ticketing.reservation.lock.LockStrategy;
import com.example.ticketing.reservation.lock.SeatReserver;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReservationService {

	private static final int MAX_PAGE_SIZE = 50;

	private final ReservationRepository reservationRepository;
	private final Map<LockStrategy, SeatReserver> seatReservers;
	private final LockStrategy defaultStrategy;
	private final ApplicationEventPublisher events;
	private final TicketingMetrics metrics;
	private final Duration paymentTimeout;
	private final Duration refundRetryDelay;
	private final ReservationQueue queue;
	private final TossPayments toss;

	/** SeatReserver 구현 빈 5개가 List로 주입된다 → 전략별 Map으로 정리 */
	public ReservationService(ReservationRepository reservationRepository, List<SeatReserver> seatReservers,
			@Value("${ticketing.reservation.lock-strategy:PESSIMISTIC}") LockStrategy defaultStrategy,
			ApplicationEventPublisher events, TicketingMetrics metrics, ReservationQueue queue, TossPayments toss,
			@Value("${ticketing.reservation.payment-timeout:10m}") Duration paymentTimeout,
			@Value("${ticketing.reservation.refund-reconciliation.retry-delay:1m}") Duration refundRetryDelay) {
		this.refundRetryDelay = refundRetryDelay;
		this.queue = queue;
		this.toss = toss;
		this.reservationRepository = reservationRepository;
		this.seatReservers = seatReservers.stream()
			.collect(Collectors.toUnmodifiableMap(SeatReserver::strategy, Function.identity()));
		this.defaultStrategy = defaultStrategy;
		this.events = events;
		this.metrics = metrics;
		this.paymentTimeout = paymentTimeout;
	}

	/** 설정(ticketing.reservation.lock-strategy)에 지정된 방식으로 좌석을 잡는다. */
	public ReservationResult reserve(Long seatId, Long memberId) {
		return reserve(seatId, memberId, defaultStrategy);
	}

	public ReservationResult reserveForShow(Long seatId, Long memberId, Long performanceId) {
		return queue.withAdmission(seatId, memberId, performanceId,
				() -> reserveAdmitted(seatId, memberId, defaultStrategy));
	}

	/** 방식을 직접 골라서 예매 (동시성 비교 테스트용) */
	public ReservationResult reserve(Long seatId, Long memberId, LockStrategy strategy) {
		return queue.withAdmission(seatId, memberId, () -> reserveAdmitted(seatId, memberId, strategy));
	}

	private ReservationResult reserveAdmitted(Long seatId, Long memberId, LockStrategy strategy) {
		long started = System.nanoTime();
		ReservationResult result;
		try {
			result = seatReservers.get(strategy).reserve(seatId, memberId);
		}
		catch (DataIntegrityViolationException e) {
			// IDENTITY INSERT가 좌석 버전 검사보다 먼저 충돌할 수 있다. 전략의 트랜잭션이 롤백된 뒤 처리한다.
			if (!(e.getMostSpecificCause() instanceof PSQLException pg)
					|| !PSQLState.UNIQUE_VIOLATION.getState().equals(pg.getSQLState())
					|| pg.getServerErrorMessage() == null
					|| !"uk_active_reservation_seat".equals(pg.getServerErrorMessage().getConstraint())) {
				throw e;
			}
			result = new ReservationResult.Rejected(seatId, ErrorCode.SEAT_NOT_AVAILABLE.message());
		}
		metrics.reservation(strategy.name(), result instanceof ReservationResult.Reserved,
				Duration.ofNanos(System.nanoTime() - started));
		return result;
	}

	/** PG 호출 전 커밋한다. 다른 요청이 먼저 환불을 시작했으면 기존 작업에 맡긴다. */
	@Transactional
	public boolean beginRefund(Long id, Long memberId) {
		Reservation reservation = checkOwner(reservationRepository.findByIdForUpdate(id), memberId);
		if (reservation.getStatus() == ReservationStatus.CANCELLED) {
			throw new BusinessException(ErrorCode.RESERVATION_ALREADY_CANCELLED);
		}
		if (reservation.getStatus() == ReservationStatus.REFUND_PENDING) {
			return false;
		}
		reservation.requestRefund(LocalDateTime.now().plus(refundRetryDelay));
		return true;
	}

	public record RefundTarget(Long memberId, String paymentKey) {
	}

	/** 조회와 선점을 분리하되 잠금 안에서 기한을 재확인한다. 작업자가 중단돼도 다시 선점할 수 있다. */
	@Transactional
	public Optional<RefundTarget> claimRefund(Long id) {
		LocalDateTime now = LocalDateTime.now();
		return reservationRepository.lockDueRefund(id, now).map(r -> {
			r.deferRefund(now.plus(refundRetryDelay));
			return new RefundTarget(r.getMemberId(), r.getPaymentKey());
		});
	}

	/**
	 * @param refundedPaymentKey 호출한 쪽이 이미 환불한 결제. 환불한 게 없으면 null
	 * @return 취소했으면 true. 환불을 확인하는 사이 결제가 확정됐으면 취소하지 않고 false (환불부터 다시 해야 한다)
	 */
	@Transactional
	public boolean cancel(Long reservationId, Long memberId, String refundedPaymentKey) {
		Reservation reservation = checkOwner(reservationRepository.findByIdForUpdate(reservationId), memberId);
		if (!Objects.equals(reservation.getPaymentKey(), refundedPaymentKey)) {
			return false;
		}
		if (refundedPaymentKey != null && reservation.getStatus() == ReservationStatus.CANCELLED) {
			return true; // 늦은 PG 응답과 대사가 겹쳐도 좌석 반환과 이벤트 발행은 한 번만 한다.
		}
		boolean refunded = reservation.getPaymentKey() != null;
		reservation.cancel();
		events.publishEvent(ReservationEvent.cancelled(reservation, refunded));
		return true;
	}

	/**
	 * 결제 시간이 지난 예매 한 건을 취소하고 좌석을 돌려준다.
	 *
	 * @return 취소했으면 true, 그 사이 결제/취소됐거나 다른 쪽이 처리 중이면 false
	 */
	@Transactional
	public boolean expire(Long reservationId, LocalDateTime cutoff) {
		Optional<Reservation> overdue = reservationRepository.lockOverdue(reservationId, cutoff);
		overdue.ifPresent(reservation -> {
			reservation.cancel();
			events.publishEvent(ReservationEvent.expired(reservation));
		});
		return overdue.isPresent();
	}

	/**
	 * 결제를 요청한다고 DB에 남기고 트랜잭션은 바로 끝낸다. PG 호출은 트랜잭션 밖에서 한다.
	 * 결제 시간이 지났으면 자동 취소 전이라도 받지 않는다 (결제를 계속 시도하며 좌석을 붙잡는 것을 막는다).
	 */
	@Transactional
	public PaymentTarget preparePayment(Long reservationId, Long memberId) {
		Reservation reservation = payable(reservationId, memberId);
		if (toss.enabled() || !reservation.orderId().equals(Reservation.orderIdOf(reservationId))) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_ORDER);
		}
		reservation.requestPayment();
		return target(reservation);
	}

	private Reservation payable(Long reservationId, Long memberId) {
		Reservation reservation = checkOwner(reservationRepository.findByIdForUpdate(reservationId), memberId);
		if (!reservation.isPending() || reservation.getReservedAt().isBefore(LocalDateTime.now().minus(paymentTimeout))) {
			throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
		}
		return reservation;
	}

	@Transactional
	public PaymentTarget checkout(Long id, Long memberId) {
		Reservation reservation = payable(id, memberId);
		if (!toss.enabled() || reservation.getPaymentRequestedAt() != null) {
			throw new BusinessException(ErrorCode.RESERVATION_NOT_PAYABLE);
		}
		reservation.openTossOrder();
		return target(reservation);
	}

	@Transactional
	public PaymentTarget prepareToss(Long id, Long memberId, String orderId, long amount) {
		Reservation reservation = payable(id, memberId);
		if (!toss.enabled() || !orderId.startsWith("penna-") || !reservation.orderId().equals(orderId)
				|| reservation.getSeat().getPrice() != amount || reservation.getPaymentRequestedAt() != null) {
			throw new BusinessException(ErrorCode.INVALID_PAYMENT_ORDER);
		}
		reservation.requestPayment();
		return target(reservation);
	}

	@Transactional(readOnly = true)
	public PaymentTarget paymentTarget(Long id) {
		return target(reservationRepository.findById(id).orElseThrow());
	}

	private PaymentTarget target(Reservation reservation) {
		return new PaymentTarget(reservation.orderId(), reservation.getSeat().getPrice());
	}

	@Transactional
	public PaymentResponse confirmPayment(Long reservationId, String paymentKey) {
		// 잠그고 읽는다: PG 승인을 기다리는 사이 자동 취소됐다면 여기서 예외 → 호출한 쪽이 PG 결제를 되돌린다
		Reservation reservation = reservationRepository.findByIdForUpdate(reservationId)
			.orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));
		if (reservation.isPaidWith(paymentKey)) {
			return PaymentResponse.from(reservation); // 같은 결제가 이미 확정됨 (결제 버튼 두 번, 대사와 겹침) → 그대로 성공
		}
		reservation.confirmPayment(paymentKey);
		// 지금 바로 알림을 보내지 않고 "확정됐다"고 알리기만 한다.
		// 듣는 쪽(@TransactionalEventListener)은 이 트랜잭션이 커밋된 뒤에야 실행된다 → 롤백되면 알림도 안 간다.
		events.publishEvent(ReservationEvent.confirmed(reservation));
		return PaymentResponse.from(reservation);
	}

	/** 처리 직전에 한 건만 선점한다. 중간에 대사를 멈춰도 나머지는 바로 처리할 수 있다. */
	@Transactional
	public Optional<LocalDateTime> claimPayment(Long id, LocalDateTime cutoff, LocalDateTime scanTime) {
		return reservationRepository.lockDuePayment(id, cutoff, scanTime)
			.map(r -> r.schedulePaymentRetry(LocalDateTime.now()));
	}

	/** PG 조회 중 새 결제 요청이나 다른 작업자의 재선점이 있었다면 그 작업의 표시를 보존한다. */
	@Transactional
	public void clearPaymentRequest(Long reservationId, LocalDateTime retryAt) {
		reservationRepository.findByIdForUpdate(reservationId)
			.filter(r -> r.ownsPaymentRetry(retryAt))
			.ifPresent(Reservation::clearPaymentRequest);
	}

	/** 취소 전에 환불할 결제가 있는지 확인한다. 결제 전이면 null */
	@Transactional(readOnly = true)
	public String findPaymentKeyToRefund(Long reservationId, Long memberId) {
		Reservation reservation = getOwnedReservation(reservationId, memberId);
		if (reservation.getStatus() == ReservationStatus.CANCELLED) {
			throw new BusinessException(ErrorCode.RESERVATION_ALREADY_CANCELLED);
		}
		return reservation.getPaymentKey();
	}

	private Reservation getOwnedReservation(Long reservationId, Long memberId) {
		return checkOwner(reservationRepository.findById(reservationId), memberId);
	}

	private Reservation checkOwner(Optional<Reservation> found, Long memberId) {
		Reservation reservation = found.orElseThrow(() -> new BusinessException(ErrorCode.RESERVATION_NOT_FOUND));
		if (!reservation.isOwnedBy(memberId)) {
			throw new BusinessException(ErrorCode.RESERVATION_FORBIDDEN);
		}
		return reservation;
	}

	/** 엔티티 → DTO 변환까지 트랜잭션 안에서 끝낸다 (open-in-view: false). */
	@Transactional(readOnly = true)
	public PageResponse<MyReservationResponse> findMyReservations(Long memberId, int page, int size) {
		PageRequest pageable = PageRequest.of(page, Math.min(size, MAX_PAGE_SIZE));
		return PageResponse
			.from(reservationRepository.findMyReservations(memberId, pageable).map(MyReservationResponse::from));
	}

	@Transactional(readOnly = true)
	public List<GradeSalesResponse> salesByGrade(Long performanceId) {
		return reservationRepository.salesByGrade(performanceId).stream().map(GradeSalesResponse::from).toList();
	}

}
