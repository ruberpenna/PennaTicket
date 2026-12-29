package com.example.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.example.ticketing.TestMembers;
import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.member.MemberRepository;
import com.example.ticketing.outbox.OutboxEvent;
import com.example.ticketing.outbox.OutboxEventRepository;
import com.example.ticketing.payment.PaymentClient.PaymentStatusResponse;
import com.example.ticketing.payment.PaymentGateway;
import com.example.ticketing.performance.Performance;
import com.example.ticketing.performance.PerformanceRepository;
import com.example.ticketing.performance.Seat;
import com.example.ticketing.performance.SeatGrade;
import com.example.ticketing.performance.SeatRepository;
import com.example.ticketing.performance.SeatStatus;
import com.example.ticketing.reservation.ReservationResult.Reserved;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/**
 * 결제 결과를 모르는 상황(타임아웃)과 결제/취소가 겹치는 상황에서 우리 DB와 PG가 어긋나지 않는지 확인한다.
 * 다른 테스트의 데이터를 건드리지 않게, 대사 대상은 요청 시각을 2000년으로 되돌린 예매뿐이다.
 */
@SpringBootTest(webEnvironment = WebEnvironment.DEFINED_PORT)
@ActiveProfiles("test")
class PaymentReconciliationTest {

	private static final LocalDateTime LONG_AGO = LocalDateTime.of(2000, 2, 1, 0, 0);

	private static final LocalDateTime CUTOFF = LONG_AGO.plusMinutes(1);

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			int port = socket.getLocalPort();
			registry.add("server.port", () -> port);
		}
		registry.add("spring.http.serviceclient.payment.read-timeout", () -> "500ms");
		registry.add("ticketing.mock-pg.slow-response-delay", () -> "1s");
	}

	@Autowired
	PaymentReconciler reconciler;

	@Autowired
	ReservationExpirer expirer;

	@Autowired
	ReservationPaymentService paymentService;

	@Autowired
	ReservationService reservationService;

	@Autowired
	PaymentGateway paymentGateway;

	@Autowired
	ReservationRepository reservationRepository;

	@Autowired
	OutboxEventRepository outboxEventRepository;

	@Autowired
	PerformanceRepository performanceRepository;

	@Autowired
	SeatRepository seatRepository;

	@Autowired
	MemberRepository memberRepository;

	@Autowired
	JdbcTemplate jdbc;

	private Performance performance;

	private Long memberId;

	private Long id;

	@BeforeEach
	void 결제_대기_예매를_하나_만든다() {
		performance = performanceRepository
			.save(new Performance("대사 테스트", "테스트홀", LocalDateTime.now().plusDays(3)));
		memberId = TestMembers.create(memberRepository);
		id = reserve("1");
	}

	/** 계속 실패하는 주문이 남으면 다른 테스트의 대사에도 걸린다. */
	@AfterEach
	void 결과를_모르는_결제를_남기지_않는다() {
		jdbc.update("""
				update reservation set payment_requested_at = null, payment_retry_count = 0, payment_retry_at = null
				 where member_id = ?
				""", memberId);
	}

	@Test
	void 환불_요청_커밋_뒤_PG_호출_전에_중단되면_대사가_환불한다() {
		paymentService.pay(id, memberId, "tok_success");
		assertThat(reservationService.beginRefund(id, memberId)).isTrue();
		assertThat(paymentService.cancel(id, memberId)).isFalse();
		assertThat(pgStatus(id)).isEqualTo("APPROVED");
		assertThat(status(id)).isEqualTo(ReservationStatus.REFUND_PENDING);
		assertThat(seatStatus(id)).isEqualTo(SeatStatus.RESERVED);
		assertThat(reservationService.claimRefund(id)).isEmpty();

		makeRefundDue();
		reconcileRefund(paymentGateway);
		assertRefundCompleted();
	}

	@Test
	void 환불_성공_응답을_잃으면_대사는_PG를_다시_취소하지_않는다() {
		paymentService.pay(id, memberId, "tok_success");
		AtomicInteger calls = new AtomicInteger();
		PaymentGateway lostResponse = new PaymentGateway(null) {
			@Override
			public void cancel(String key) {
				calls.incrementAndGet();
				paymentGateway.cancel(key);
				throw new ResourceAccessException("환불 응답 유실");
			}

			@Override
			public Optional<PaymentStatusResponse> find(String orderId) {
				return paymentGateway.find(orderId);
			}
		};
		var service = new ReservationPaymentService(reservationService, lostResponse, null);
		var controller = new ReservationController(reservationService, service);
		assertThat(controller.cancel(memberId, id).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
		assertThat(pgStatus(id)).isEqualTo("CANCELLED");
		assertThat(status(id)).isEqualTo(ReservationStatus.REFUND_PENDING);
		assertThat(seatStatus(id)).isEqualTo(SeatStatus.RESERVED);

		makeRefundDue();
		reconcileRefund(lostResponse);
		assertThat(calls.get()).isOne();
		assertRefundCompleted();
	}

	@Test
	void 환불_조회_장애가_나면_좌석을_유지하고_다음_대사에서_복구한다() {
		paymentService.pay(id, memberId, "tok_success");
		reservationService.beginRefund(id, memberId);
		makeRefundDue();
		reconcileRefund(new BrokenOrdersGateway(id));
		assertThat(status(id)).isEqualTo(ReservationStatus.REFUND_PENDING);
		assertThat(seatStatus(id)).isEqualTo(SeatStatus.RESERVED);
		assertThat(reservationService.claimRefund(id)).isEmpty();
		makeRefundDue();
		reconcileRefund(paymentGateway);
		assertRefundCompleted();
	}

	@Test
	void 두_대사와_늦은_환불_응답이_겹쳐도_취소_이벤트는_한번만_기록된다() throws Exception {
		String key = paymentService.pay(id, memberId, "tok_success").paymentKey();
		reservationService.beginRefund(id, memberId);
		makeRefundDue();
		Callable<Void> worker = () -> {
			reconcileRefund(paymentGateway);
			return null;
		};
		race(worker, worker);
		assertRefundCompleted();
		assertThat(reservationService.cancel(id, memberId, key)).isTrue();
		assertRefundCompleted();
	}

	private void makeRefundDue() {
		jdbc.update("update reservation set refund_retry_at = ? where id = ?", LONG_AGO, id);
	}

	private void reconcileRefund(PaymentGateway gateway) {
		new RefundReconciler(reservationRepository, reservationService, gateway).reconcileDueBefore(CUTOFF);
	}

	private void assertRefundCompleted() {
		assertThat(pgStatus(id)).isEqualTo("CANCELLED");
		assertThat(status(id)).isEqualTo(ReservationStatus.CANCELLED);
		assertThat(seatStatus(id)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(outboxEventRepository.findByAggregateTypeAndAggregateIdOrderById("Reservation", id))
			.extracting(OutboxEvent::getEventType)
			.containsExactly("Confirmed", "Cancelled");
	}

	@Test
	void 승인됐는데_응답을_못_받은_결제는_대사로_확정된다() {
		payAndLoseResponse();
		assertThat(status(id)).isEqualTo(ReservationStatus.PENDING);
		assertThat(pgStatus(id)).as("돈은 이미 빠져나갔다").isEqualTo("APPROVED");

		reconcileNow();

		Reservation reservation = reservationRepository.findById(id).orElseThrow();
		assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
		assertThat(reservation.getPaymentKey()).startsWith("pay_");
		assertThat(reservation.getPaymentRequestedAt()).isNull();
		assertThat(outboxEventRepository.findByAggregateTypeAndAggregateIdOrderById("Reservation", id))
			.extracting(OutboxEvent::getEventType)
			.containsExactly("Confirmed");
	}

	@Test
	void 결과를_모르는_동안에는_시간이_지나도_자동_취소하지_않는다() {
		payAndLoseResponse();
		jdbc.update("update reservation set reserved_at = ? where id = ?", LONG_AGO, id);

		expirer.cancelReservedBefore(CUTOFF);
		assertThat(status(id)).isEqualTo(ReservationStatus.PENDING);

		reconcileNow();
		assertThat(status(id)).isEqualTo(ReservationStatus.CONFIRMED);
	}

	@Test
	void 결과를_모르는_사이_사용자가_취소했으면_대사가_환불한다() {
		payAndLoseResponse();
		paymentService.cancel(id, memberId);
		assertThat(pgStatus(id)).isEqualTo("APPROVED");

		reconcileNow();

		assertThat(pgStatus(id)).isEqualTo("CANCELLED");
		assertThat(status(id)).isEqualTo(ReservationStatus.CANCELLED);
		assertThat(requestedAt(id)).isNull();
	}

	@Test
	void 거절된_결제는_대사_뒤에_자동_취소_대상이_된다() {
		assertThatThrownBy(() -> paymentService.pay(id, memberId, "tok_declined")).isInstanceOf(BusinessException.class);
		jdbc.update("update reservation set reserved_at = ? where id = ?", LONG_AGO, id);

		reconcileNow();
		assertThat(status(id)).isEqualTo(ReservationStatus.PENDING);
		assertThat(requestedAt(id)).isNull();

		expirer.cancelReservedBefore(CUTOFF);
		assertThat(status(id)).isEqualTo(ReservationStatus.CANCELLED);
	}

	@Test
	void 방금_요청한_결제는_아직_건드리지_않는다() {
		payAndLoseResponse();

		reconciler.reconcileRequestedBefore(CUTOFF);

		assertThat(status(id)).isEqualTo(ReservationStatus.PENDING);
		assertThat(requestedAt(id)).isNotNull();
	}

	@Test
	void 한_주문의_PG_조회가_계속_실패해도_뒤의_결제는_확정된다() {
		Long broken = unresolved("B1", 0);
		payAndLoseResponse();
		requestedLongAgo(id, 1);

		reconcilerWith(new BrokenOrdersGateway(broken)).reconcileRequestedBefore(CUTOFF);

		assertThat(status(id)).isEqualTo(ReservationStatus.CONFIRMED);
		assertThat(requestedAt(broken)).as("실패한 건은 다음 주기에 다시 확인한다").isNotNull();
	}

	@Test
	void 맨_앞의_여러_주문이_계속_실패해도_다음_주기에는_뒤의_결제가_확정된다() {
		BrokenOrdersGateway gateway = new BrokenOrdersGateway(unresolved("B1", 0), unresolved("B2", 1),
				unresolved("B3", 2));
		payAndLoseResponse();
		requestedLongAgo(id, 3);
		reconcilerWith(gateway).reconcileRequestedBefore(CUTOFF);
		assertThat(gateway.asked).hasSize(3);
		reconcilerWith(gateway).reconcileRequestedBefore(CUTOFF); // 새 인스턴스도 DB에 저장된 기한을 따른다

		assertThat(status(id)).isEqualTo(ReservationStatus.CONFIRMED);
	}

	@Test
	void 오래된_실패_백건이_재시도_가능해도_먼저_기다린_새_주문을_처리한다() {
		Long[] broken = new Long[100];
		for (int i = 0; i < broken.length; i++) {
			broken[i] = unresolved("E" + i, 0);
		}
		jdbc.update("""
				update reservation set payment_retry_count = 1, payment_retry_at = ?
				 where member_id = ? and payment_requested_at is not null
				""", LONG_AGO.plusMinutes(2), memberId);
		requestedLongAgo(id, 1);
		BrokenOrdersGateway gateway = new BrokenOrdersGateway(broken);
		reconcilerWith(gateway).reconcileRequestedBefore(CUTOFF);
		assertThat(gateway.asked.getFirst()).isEqualTo(Reservation.orderIdOf(id));
		assertThat(requestedAt(id)).isNull();
	}

	@Test
	void 조회_실패_간격은_한시간까지_늘어나고_복구되면_초기화된다() {
		requestedLongAgo(id, 0);
		BrokenOrdersGateway gateway = new BrokenOrdersGateway(id);
		int attempts = 0;
		for (int minutes : new int[] { 1, 2, 4, 8, 16, 32, 60, 60 }) {
			LocalDateTime start = LocalDateTime.now().minusSeconds(1);
			reconcilerWith(gateway).reconcileRequestedBefore(CUTOFF);
			reconcilerWith(gateway).reconcileRequestedBefore(CUTOFF);
			assertThat(gateway.asked).hasSize(++attempts);
			assertThat(retryCount()).isEqualTo(attempts);
			assertThat(retryAt()).isBetween(start.plusMinutes(minutes), LocalDateTime.now().plusMinutes(minutes));
			jdbc.update("update reservation set payment_retry_at = ? where id = ?", LONG_AGO, id);
		}
		reconciler.reconcileRequestedBefore(CUTOFF);
		assertThat(requestedAt(id)).isNull();
		assertThat(retryCount()).isZero();
		assertThat(retryAt()).isNull();
	}

	@Test
	void 요청을_선점한_작업자가_중단되면_기한_후_다시_선점한다() {
		requestedLongAgo(id, 0);
		LocalDateTime now = LocalDateTime.now();
		LocalDateTime first = reservationService.claimPayment(id, CUTOFF, now).orElseThrow();
		assertThat(reservationService.claimPayment(id, CUTOFF, now)).isEmpty();
		jdbc.update("update reservation set payment_retry_at = ? where id = ?", LONG_AGO, id);
		LocalDateTime second = reservationService.claimPayment(id, CUTOFF, now).orElseThrow();
		reservationService.clearPaymentRequest(id, first);
		assertThat(retryAt()).isEqualTo(second);
		reservationService.clearPaymentRequest(id, second);
		assertThat(requestedAt(id)).isNull();
	}

	@Test
	void 대사_중_다시_결제하면_이전_재시도를_지우고_새_요청을_보존한다() {
		requestedLongAgo(id, 0);
		LocalDateTime first = reservationService.claimPayment(id, CUTOFF, LocalDateTime.now()).orElseThrow();
		reservationService.preparePayment(id, memberId);
		reservationService.clearPaymentRequest(id, first);
		assertThat(requestedAt(id)).isAfter(CUTOFF);
		assertThat(retryCount()).isZero();
		assertThat(retryAt()).isNull();
	}

	private int retryCount() {
		return jdbc.queryForObject("select payment_retry_count from reservation where id = ?", Integer.class, id);
	}

	private LocalDateTime retryAt() {
		return jdbc.queryForObject("select payment_retry_at from reservation where id = ?", LocalDateTime.class, id);
	}

	@Test
	void PG가_죽어_있으면_세_건만_확인하고_멈춘다() {
		BrokenOrdersGateway deadPg = new BrokenOrdersGateway(unresolved("B1", 0), unresolved("B2", 1),
				unresolved("B3", 2), unresolved("B4", 3), unresolved("B5", 4));

		reconcilerWith(deadPg).reconcileRequestedBefore(CUTOFF);

		assertThat(deadPg.asked).as("나머지도 타임아웃만 기다리게 되므로").hasSize(3);
	}

	@Test
	void 결제_시간이_지난_예매는_자동_취소_전이라도_결제를_받지_않는다() {
		jdbc.update("update reservation set reserved_at = ? where id = ?", LocalDateTime.now().minusMinutes(11), id);

		assertThatThrownBy(() -> paymentService.pay(id, memberId, "tok_success"))
			.isInstanceOfSatisfying(BusinessException.class,
					e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.RESERVATION_NOT_PAYABLE));
		assertThat(pgStatus(id)).isEqualTo("NONE");
	}

	@Test
	void 환불을_확인하는_사이_결제가_확정되면_그대로_취소하지_않는다() {
		assertThat(reservationService.findPaymentKeyToRefund(id, memberId)).isNull(); // 환불할 것 없음으로 판단한 직후
		paymentService.pay(id, memberId, "tok_success"); // 결제가 확정됨

		assertThat(reservationService.cancel(id, memberId, null)).isFalse();
		assertThat(status(id)).isEqualTo(ReservationStatus.CONFIRMED);
	}

	@Test
	void 결제와_취소가_동시에_일어나도_취소된_예매의_돈은_남지_않는다() throws Exception {
		for (int i = 0; i < 20; i++) {
			Long target = reserve("C" + i);
			race(() -> paymentService.pay(target, memberId, "tok_success"), () -> {
				paymentService.cancel(target, memberId);
				return null;
			});

			// 취소는 항상 성공한다. 결제가 먼저 됐든 나중에 됐든 PG에 승인된 채로 남으면 안 된다.
			assertThat(status(target)).isEqualTo(ReservationStatus.CANCELLED);
			assertThat(pgStatus(target)).as("%d번째", i).isIn("NONE", "CANCELLED");
			assertThat(seatStatus(target)).isEqualTo(SeatStatus.AVAILABLE);
		}
	}

	@Test
	void 결제_버튼을_동시에_두_번_눌러도_확정된_결제가_환불되지_않는다() throws Exception {
		for (int i = 0; i < 20; i++) {
			Long target = reserve("D" + i);
			race(() -> paymentService.pay(target, memberId, "tok_success"),
					() -> paymentService.pay(target, memberId, "tok_success"));

			assertThat(status(target)).isEqualTo(ReservationStatus.CONFIRMED);
			assertThat(pgStatus(target)).as("%d번째", i).isEqualTo("APPROVED");
		}
	}

	@Test
	void 같은_주문을_동시에_승인_요청해도_PG는_한_번만_승인한다() throws Exception {
		for (int i = 0; i < 10; i++) {
			String orderId = "IDEMPOTENT-" + System.nanoTime();
			CyclicBarrier start = new CyclicBarrier(10);
			Callable<String> approve = () -> {
				start.await();
				return paymentGateway.approve(orderId, 1_000, "tok_success").paymentKey();
			};
			Set<String> paymentKeys = new HashSet<>();
			try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
				for (Future<String> key : executor.invokeAll(Collections.nCopies(10, approve))) {
					paymentKeys.add(key.get());
				}
			}
			assertThat(paymentKeys).hasSize(1);
		}
	}

	/** 정해진 주문만 조회할 때마다 500이 나는 PG. 나머지는 모의 PG에 그대로 묻는다. */
	private class BrokenOrdersGateway extends PaymentGateway {

		private final Set<String> broken;

		private final List<String> asked = new ArrayList<>();

		BrokenOrdersGateway(Long... reservationIds) {
			super(null);
			this.broken = Stream.of(reservationIds).map(Reservation::orderIdOf).collect(Collectors.toSet());
		}

		@Override
		public Optional<PaymentStatusResponse> find(String orderId) {
			asked.add(orderId);
			if (broken.contains(orderId)) {
				throw HttpServerErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "조회 오류", HttpHeaders.EMPTY,
						new byte[0], null);
			}
			return paymentGateway.find(orderId);
		}

	}

	private PaymentReconciler reconcilerWith(PaymentGateway gateway) {
		return new PaymentReconciler(reservationRepository, reservationService, paymentService, gateway,
				Duration.ofSeconds(30));
	}

	/** 결제 결과를 모르는 예매. order가 작을수록 오래돼서 먼저 확인한다. */
	private Long unresolved(String seatNumber, int order) {
		Long reservationId = reserve(seatNumber);
		requestedLongAgo(reservationId, order);
		return reservationId;
	}

	private void requestedLongAgo(Long reservationId, int order) {
		jdbc.update("update reservation set payment_requested_at = ? where id = ?", LONG_AGO.plusSeconds(order),
				reservationId);
	}

	/** 두 작업을 동시에 시작한다. 업무 예외(이미 취소됨, 결제 불가)는 정상적인 결과라 무시하고, 나머지 예외는 테스트를 실패시킨다. */
	private static void race(Callable<?> first, Callable<?> second) throws Exception {
		CyclicBarrier start = new CyclicBarrier(2);
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			Future<?> a = executor.submit(() -> runAfter(start, first));
			Future<?> b = executor.submit(() -> runAfter(start, second));
			a.get();
			b.get();
		}
	}

	private static Object runAfter(CyclicBarrier start, Callable<?> task) throws Exception {
		start.await();
		try {
			return task.call();
		}
		catch (BusinessException e) {
			return e;
		}
	}

	private void payAndLoseResponse() {
		assertThatThrownBy(() -> paymentService.pay(id, memberId, "tok_lost_response"))
			.isInstanceOfSatisfying(BusinessException.class,
					e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PAYMENT_UNAVAILABLE));
	}

	/** 요청한 지 오래된 것처럼 만들고 대사를 돌린다 */
	private void reconcileNow() {
		requestedLongAgo(id, 0);
		reconciler.reconcileRequestedBefore(CUTOFF);
	}

	private Long reserve(String seatNumber) {
		Long seatId = seatRepository.save(new Seat(performance, "F", seatNumber, SeatGrade.S, 99_000)).getId();
		return ((Reserved) reservationService.reserve(seatId, memberId)).reservationId();
	}

	private ReservationStatus status(Long reservationId) {
		return reservationRepository.findById(reservationId).orElseThrow().getStatus();
	}

	private LocalDateTime requestedAt(Long reservationId) {
		return reservationRepository.findById(reservationId).orElseThrow().getPaymentRequestedAt();
	}

	private String pgStatus(Long reservationId) {
		return paymentGateway.find("R-" + reservationId).map(PaymentStatusResponse::status).orElse("NONE");
	}

	private SeatStatus seatStatus(Long reservationId) {
		Long seatId = jdbc.queryForObject("select seat_id from reservation where id = ?", Long.class, reservationId);
		return seatRepository.findById(seatId).orElseThrow().getStatus();
	}

}
