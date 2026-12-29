package com.example.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import com.example.ticketing.TestMembers;
import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.member.MemberRepository;
import com.example.ticketing.notification.NotificationAwait;
import com.example.ticketing.notification.NotificationRepository;
import com.example.ticketing.notification.NotificationType;
import com.example.ticketing.outbox.OutboxEvent;
import com.example.ticketing.outbox.OutboxEventRepository;
import com.example.ticketing.outbox.OutboxRelay;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 결제하지 않은 예매의 자동 취소.
 * 테스트 DB에는 다른 테스트가 남긴 PENDING 예매가 많다. 이 테스트의 예매만 2000년으로 되돌리고
 * 기준 시각도 2000년으로 주어, 다른 데이터는 건드리지 않는다.
 */
@SpringBootTest
@ActiveProfiles("test")
class ReservationExpiryTest {

	private static final LocalDateTime LONG_AGO = LocalDateTime.of(2000, 1, 1, 0, 0);

	private static final LocalDateTime CUTOFF = LONG_AGO.plusMinutes(10);

	@Autowired
	ReservationExpirer expirer;

	@Autowired
	ReservationService reservationService;

	@Autowired
	ReservationRepository reservationRepository;

	@Autowired
	PerformanceRepository performanceRepository;

	@Autowired
	SeatRepository seatRepository;

	@Autowired
	MemberRepository memberRepository;

	@Autowired
	OutboxEventRepository outboxEventRepository;

	@Autowired
	NotificationRepository notificationRepository;

	@Autowired
	OutboxRelay outboxRelay;

	@Autowired
	JdbcTemplate jdbc;

	private Performance performance;

	private Long memberId;

	@BeforeEach
	void 공연과_회원을_만든다() {
		performance = performanceRepository
			.save(new Performance("자동취소 테스트", "테스트홀", LocalDateTime.now().plusDays(3)));
		memberId = TestMembers.create(memberRepository);
	}

	@Test
	void 같은_시각의_예매_101건을_한_주기에_빠짐없이_처리한다() {
		var ids = IntStream.rangeClosed(1, 101).mapToObj(i -> reserveAt("B" + i, LONG_AGO)).toList();
		assertThat(expirer.cancelReservedBefore(CUTOFF)).isEqualTo(101);
		assertThat(expirer.cancelReservedBefore(CUTOFF)).isZero();
		assertThat(jdbc.queryForObject("""
				select count(*) from reservation r join seat s on s.id = r.seat_id
				where r.member_id = ? and r.status = 'CANCELLED' and s.status = 'AVAILABLE'
				""", Integer.class, memberId)).isEqualTo(ids.size());
		assertThat(jdbc.queryForObject("""
				select count(*) from outbox_event e join reservation r on r.id = e.aggregate_id
				where r.member_id = ? and e.aggregate_type = 'Reservation' and e.event_type = 'Cancelled'
				""", Integer.class, memberId)).isEqualTo(ids.size());
	}

	@Test
	void 최대_배치에_도달하면_멈추고_다음_실행에서_나머지를_처리한다() {
		var limited = new ReservationExpirer(reservationRepository, reservationService, Duration.ofMinutes(10),
				2, 2, Duration.ofSeconds(20));
		Long newest = reserveAt("5", LONG_AGO.plusSeconds(1));
		for (int i = 1; i <= 4; i++) {
			reserveAt(String.valueOf(i), LONG_AGO);
		}
		assertThat(limited.cancelReservedBefore(CUTOFF)).isEqualTo(4);
		assertThat(status(newest)).isEqualTo(ReservationStatus.PENDING);
		assertThat(limited.cancelReservedBefore(CUTOFF)).isOne();
		assertThat(status(newest)).isEqualTo(ReservationStatus.CANCELLED);
	}

	@Test
	void 실행_시간을_넘기면_배치_도중에도_다음_건은_시작하지_않는다() {
		Long first = reserveAt("1", LONG_AGO);
		Long second = reserveAt("2", LONG_AGO);
		var limited = new ReservationExpirer(reservationRepository, reservationService, Duration.ofMinutes(10),
				2, 2, Duration.ofSeconds(1));
		assertThat(limited.cancelReservedBefore(CUTOFF,
				() -> status(first) == ReservationStatus.CANCELLED ? Duration.ofSeconds(1).toNanos() : 0L)).isOne();
		assertThat(status(second)).isEqualTo(ReservationStatus.PENDING);
		assertThat(expirer.cancelReservedBefore(CUTOFF)).isOne();
	}

	@Test
	void 첫_배치_전체가_잠겨도_다음_배치를_처리하고_잠금_해제_뒤_재시도한다() throws Exception {
		var limited = new ReservationExpirer(reservationRepository, reservationService, Duration.ofMinutes(10),
				1, 2, Duration.ofSeconds(20));
		Long locked = reserveAt("1", LONG_AGO);
		Long next = reserveAt("2", LONG_AGO);
		try (var connection = jdbc.getDataSource().getConnection()) {
			connection.setAutoCommit(false);
			try (var statement = connection.prepareStatement("select id from reservation where id = ? for update")) {
				statement.setLong(1, locked);
				try (var rows = statement.executeQuery()) {
					assertThat(rows.next()).isTrue();
				}
				assertThat(limited.cancelReservedBefore(CUTOFF)).isOne();
				assertThat(status(locked)).isEqualTo(ReservationStatus.PENDING);
				assertThat(status(next)).isEqualTo(ReservationStatus.CANCELLED);
			}
			finally {
				connection.rollback();
			}
		}
		assertThat(limited.cancelReservedBefore(CUTOFF)).isOne();
		assertThat(seatStatus(locked)).isEqualTo(SeatStatus.AVAILABLE);
	}

	@Test
	void 결제_시간이_지나면_취소되고_좌석을_다시_예매할_수_있다() {
		Long id = reserveAt("1", LONG_AGO);

		assertThat(expirer.cancelReservedBefore(CUTOFF)).isEqualTo(1);

		assertThat(status(id)).isEqualTo(ReservationStatus.CANCELLED);
		assertThat(seatStatus(id)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(reservationService.reserve(seatId(id), TestMembers.create(memberRepository)))
			.isInstanceOf(Reserved.class);
	}

	@Test
	void 아직_시간이_남은_예매는_그대로_둔다() {
		Long id = reserveAt("1", CUTOFF.plusSeconds(1));
		try {
			expirer.cancelReservedBefore(CUTOFF);

			assertThat(status(id)).isEqualTo(ReservationStatus.PENDING);
			assertThat(seatStatus(id)).isEqualTo(SeatStatus.RESERVED);
		}
		finally {
			reservationService.cancel(id, memberId, null);
		}
	}

	@Test
	void 결제된_예매는_오래됐어도_취소하지_않는다() {
		Long id = reserveAt("1", LONG_AGO);
		reservationService.confirmPayment(id, "pay_expiry_test");

		expirer.cancelReservedBefore(CUTOFF);

		assertThat(reservationService.expire(id, CUTOFF)).as("id를 뽑은 뒤 결제된 경우").isFalse();
		assertThat(status(id)).isEqualTo(ReservationStatus.CONFIRMED);
		assertThat(seatStatus(id)).isEqualTo(SeatStatus.RESERVED);
	}

	@Test
	void 자동_취소된_뒤에는_결제를_확정할_수_없다() {
		Long id = reserveAt("1", LONG_AGO);
		expirer.cancelReservedBefore(CUTOFF);

		assertThatThrownBy(() -> reservationService.confirmPayment(id, "pay_too_late"))
			.isInstanceOfSatisfying(BusinessException.class,
					e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.RESERVATION_NOT_PAYABLE));
	}

	@Test
	void 자동_취소되면_결제_시간_초과_알림이_간다() throws InterruptedException {
		reserveAt("7", LONG_AGO);
		expirer.cancelReservedBefore(CUTOFF);

		assertThat(NotificationAwait.await(notificationRepository, outboxRelay, memberId, 1)).singleElement()
			.satisfies(n -> {
				assertThat(n.getType()).isEqualTo(NotificationType.RESERVATION_CANCELLED);
				assertThat(n.getMessage()).contains("자동취소 테스트", "7번", "결제 시간이 지나");
			});
	}

	@Test
	void 결제_확정과_자동_취소가_동시에_일어나도_하나만_성공한다() throws Exception {
		for (int i = 0; i < 30; i++) {
			Long id = reserveAt("R" + i, LONG_AGO);
			CyclicBarrier start = new CyclicBarrier(2);
			boolean confirmed;
			boolean expired;
			try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
				Future<Boolean> confirm = executor.submit(() -> {
					start.await();
					try {
						reservationService.confirmPayment(id, "pay_race");
						return true;
					}
					catch (BusinessException e) {
						return false;
					}
				});
				Future<Boolean> expire = executor.submit(() -> {
					start.await();
					return reservationService.expire(id, CUTOFF);
				});
				confirmed = confirm.get();
				expired = expire.get();
			}

			assertThat(confirmed).as("%d번째: 확정과 만료 중 정확히 하나만", i).isNotEqualTo(expired);
			assertThat(status(id)).isEqualTo(confirmed ? ReservationStatus.CONFIRMED : ReservationStatus.CANCELLED);
			assertThat(seatStatus(id)).isEqualTo(confirmed ? SeatStatus.RESERVED : SeatStatus.AVAILABLE);
			List<OutboxEvent> events = outboxEventRepository.findByAggregateTypeAndAggregateIdOrderById("Reservation",
					id);
			assertThat(events).extracting(OutboxEvent::getEventType)
				.containsExactly(confirmed ? "Confirmed" : "Cancelled");
		}
	}

	/** 다음 테스트가 릴레이를 실행할 때 이 테스트의 대량 취소 알림까지 전송하지 않도록 격리한다. */
	@AfterEach
	void 이번_테스트_회원의_미발행_이벤트만_정리한다() {
		jdbc.update("""
				delete from outbox_event e using reservation r
				where e.aggregate_type = 'Reservation' and e.aggregate_id = r.id
				  and r.member_id = ? and e.published_at is null
				""", memberId);
	}

	private Long reserveAt(String seatNumber, LocalDateTime reservedAt) {
		Long seatId = seatRepository.save(new Seat(performance, "E", seatNumber, SeatGrade.S, 99_000)).getId();
		Long id = ((Reserved) reservationService.reserve(seatId, memberId)).reservationId();
		jdbc.update("update reservation set reserved_at = ? where id = ?", reservedAt, id);
		return id;
	}

	private ReservationStatus status(Long id) {
		return reservationRepository.findById(id).orElseThrow().getStatus();
	}

	private Long seatId(Long id) {
		return jdbc.queryForObject("select seat_id from reservation where id = ?", Long.class, id);
	}

	private SeatStatus seatStatus(Long id) {
		return seatRepository.findById(seatId(id)).orElseThrow().getStatus();
	}

}
