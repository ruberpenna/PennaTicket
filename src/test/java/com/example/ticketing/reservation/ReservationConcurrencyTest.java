package com.example.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import com.example.ticketing.TestMembers;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.member.MemberRepository;
import com.example.ticketing.performance.Performance;
import com.example.ticketing.performance.PerformanceRepository;
import com.example.ticketing.performance.Seat;
import com.example.ticketing.performance.SeatGrade;
import com.example.ticketing.performance.SeatRepository;
import com.example.ticketing.performance.SeatStatus;
import com.example.ticketing.reservation.ReservationResult.Rejected;
import com.example.ticketing.reservation.ReservationResult.Reserved;
import com.example.ticketing.reservation.lock.LockStrategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** 실제 PostgreSQL(ticketing_test) + Redis 위에서, 5가지 방식 모두 "한 좌석에 한 명"을 지키는지 검증한다. */
@SpringBootTest
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReservationConcurrencyTest {

	private static final int USERS = 100;

	@Autowired
	ReservationService reservationService;

	@Autowired
	PerformanceRepository performanceRepository;

	@Autowired
	SeatRepository seatRepository;

	@Autowired
	ReservationRepository reservationRepository;

	@Autowired
	MemberRepository memberRepository;

	@Autowired
	JdbcTemplate jdbc;

	private List<Long> memberIds;

	@BeforeAll
	void 회원_100명을_만든다() {
		memberIds = IntStream.range(0, USERS).mapToObj(i -> TestMembers.create(memberRepository)).toList();
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(value = ReservationStatus.class, names = "CANCELLED", mode = EnumSource.Mode.EXCLUDE)
	void 앱을_거치지_않아도_DB가_점유중인_좌석의_중복을_막는다(ReservationStatus status) {
		Long seatId = createSeat();
		Long owner = memberIds.getFirst();
		Long id = ((Reserved) reservationService.reserve(seatId, owner)).reservationId();
		if (status != ReservationStatus.PENDING) {
			reservationService.confirmPayment(id, "test-payment-" + id);
		}
		if (status == ReservationStatus.REFUND_PENDING) {
			reservationService.beginRefund(id, owner);
		}
		assertThat(reservationRepository.findById(id).orElseThrow().getStatus()).isEqualTo(status);
		assertThatThrownBy(() -> jdbc.update("""
				insert into reservation(seat_id, member_id, status, reserved_at)
				values (?, ?, 'PENDING', current_timestamp)
				""", seatId, memberIds.getLast())).isInstanceOf(DuplicateKeyException.class);
		assertThat(reservationRepository.countBySeatId(seatId)).isOne();
		if (status == ReservationStatus.REFUND_PENDING) {
			reservationService.cancel(id, owner, "test-payment-" + id);
		}
	}

	@Test
	void 취소_이력을_남기고_재예매할_수_있지만_이전_예매를_되살릴_수_없다() {
		Long seatId = createSeat();
		Long owner = memberIds.getFirst();
		Long oldId = ((Reserved) reservationService.reserve(seatId, owner)).reservationId();
		reservationService.cancel(oldId, owner, null);
		assertThat(reservationService.reserve(seatId, memberIds.getLast())).isInstanceOf(Reserved.class);
		assertThat(reservationRepository.countBySeatId(seatId)).isEqualTo(2);
		assertThatThrownBy(() -> jdbc.update("update reservation set status = 'PENDING' where id = ?", oldId))
			.isInstanceOf(DuplicateKeyException.class);
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(LockStrategy.class)
	void 좌석이_비어있다고_표시돼도_인덱스_충돌은_예매_거절로_처리한다(LockStrategy strategy) {
		Long seatId = createSeat();
		reservationService.reserve(seatId, memberIds.getFirst());
		// 좌석 상태와 예매 내역이 어긋난 상황을 만들어 모든 전략에서 INSERT까지 진행시킨다.
		jdbc.update("update seat set status = 'AVAILABLE' where id = ?", seatId);
		try {
			assertThat(reservationService.reserve(seatId, memberIds.getLast(), strategy))
				.isEqualTo(new Rejected(seatId, ErrorCode.SEAT_NOT_AVAILABLE.message()));
			assertThat(reservationRepository.countBySeatId(seatId)).isOne();
			assertThat(seatRepository.findById(seatId).orElseThrow().getStatus()).isEqualTo(SeatStatus.AVAILABLE);
		}
		finally {
			jdbc.update("update seat set status = 'RESERVED' where id = ?", seatId);
		}
	}

	@Test
	void 회원_외래키_오류는_좌석_중복으로_처리하지_않는다() {
		Long seatId = createSeat();
		assertThatThrownBy(() -> reservationService.reserve(seatId, -1L))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(reservationRepository.countBySeatId(seatId)).isZero();
	}

	private Long createSeat() {
		Performance performance = performanceRepository
			.save(new Performance("좌석 중복 방지", "테스트홀", LocalDateTime.now().plusDays(1)));
		return seatRepository.save(new Seat(performance, "Z", "1", SeatGrade.S, 100_000)).getId();
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(LockStrategy.class)
	void 같은_좌석에_100명이_동시에_예매해도_한_명만_성공한다(LockStrategy strategy) throws Exception {
		// 실제 DB라 데이터가 남는다: 실행할 때마다 새 공연을 만들어 좌석 유니크 제약과 겹치지 않게 한다
		Performance performance = performanceRepository
			.save(new Performance("동시성 테스트 " + strategy, "테스트홀", LocalDateTime.now().plusDays(1)));
		Seat seat = seatRepository.save(new Seat(performance, "Z", "1", SeatGrade.S, 100_000));

		List<Future<ReservationResult>> futures = new ArrayList<>();
		// Java 21 가상 스레드: 스레드 100개를 부담 없이 만든다
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (Long memberId : memberIds) {
				futures.add(executor.submit(() -> reservationService.reserve(seat.getId(), memberId, strategy)));
			}
		}

		long successCount = 0;
		for (Future<ReservationResult> future : futures) {
			if (future.get() instanceof Reserved) { // 예외 없이 모두 Reserved 또는 Rejected여야 한다
				successCount++;
			}
		}
		assertThat(successCount).isEqualTo(1);
		assertThat(seatRepository.findById(seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.RESERVED);
		assertThat(reservationRepository.countBySeatId(seat.getId())).isEqualTo(1);
	}

}
