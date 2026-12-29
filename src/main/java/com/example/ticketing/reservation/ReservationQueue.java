package com.example.ticketing.reservation;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.performance.PerformanceRepository;
import com.example.ticketing.performance.SeatRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

@Service
public class ReservationQueue implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(ReservationQueue.class);
	private static final RedisScript<Long> SCRIPT = RedisScript.of(
			new ClassPathResource("reservation-queue.lua"), Long.class);

	private final StringRedisTemplate redis;
	private final PerformanceRepository performances;
	private final SeatRepository seats;
	private final ConcurrentLookup<Boolean> shows = new ConcurrentLookup<>();
	private final ConcurrentLookup<Optional<Long>> seatShows = new ConcurrentLookup<>();
	private final boolean enabled;
	private final int capacity;
	private final Duration admission;
	private final Duration heartbeat;

	public ReservationQueue(StringRedisTemplate redis, PerformanceRepository performances, SeatRepository seats,
			@Value("${ticketing.reservation.queue.enabled:false}") boolean enabled,
			@Value("${ticketing.reservation.queue.capacity:100}") int capacity,
			@Value("${ticketing.reservation.queue.admission:2m}") Duration admission,
			@Value("${ticketing.reservation.queue.heartbeat:1m}") Duration heartbeat) {
		if (capacity < 1 || capacity > 10000 || admission.toMillis() < 1 || heartbeat.toMillis() < 1) {
			throw new IllegalArgumentException("Invalid reservation queue settings");
		}
		this.redis = redis;
		this.performances = performances;
		this.seats = seats;
		this.enabled = enabled;
		this.capacity = capacity;
		this.admission = admission;
		this.heartbeat = heartbeat;
	}

	public record Status(String status, long position, long remainingMs) {
	}

	@Override
	public void run(ApplicationArguments args) {
		if (!enabled) {
			return;
		}
		// 준비 완료 전에 쿼리와 Lua 스크립트를 로드한다. 실제 대기열에는 등록하지 않는다.
		performances.existsById(-1L);
		seats.findPerformanceId(-1L);
		for (int i = 0; i < 16; i++) {
			update(-1L, -1L, "status");
			execute(-1L, -1L, "claim", "", -1L);
		}
		log.info("Reservation queue warmup complete");
	}

	Status update(Long performanceId, Long memberId, String action) {
		if (!enabled) {
			return new Status("DISABLED", 0, 0);
		}
		if (action.equals("join") && !shows.get(performanceId, performances::existsById)) {
			throw new BusinessException(ErrorCode.PERFORMANCE_NOT_FOUND);
		}
		long result = execute(performanceId, memberId, action, "", null);
		if (result < 0) {
			return new Status("ADMITTED", 0, -result);
		}
		return new Status(result == 0 ? "ABSENT" : "WAITING", result, 0);
	}

	ReservationResult withAdmission(Long seatId, Long memberId, Supplier<ReservationResult> reserve) {
		return withAdmission(seatId, memberId, null, reserve);
	}

	private Long showOf(Long seatId) {
		return seatShows.get(seatId, seats::findPerformanceId)
			.orElseThrow(() -> new BusinessException(ErrorCode.SEAT_NOT_FOUND));
	}

	ReservationResult withAdmission(Long seatId, Long memberId, Long hint, Supplier<ReservationResult> reserve) {
		if (!enabled) {
			return reserve.get();
		}
		Long performanceId = hint == null ? showOf(seatId) : hint;
		String request = UUID.randomUUID().toString();
		long claim = execute(performanceId, memberId, "claim", request, seatId);
		if (claim == 2) {
			return new ReservationResult.Rejected(seatId, ErrorCode.SEAT_NOT_AVAILABLE.message());
		}
		if (claim != 1) {
			throw new BusinessException(ErrorCode.QUEUE_REQUIRED);
		}
		try {
			// 요청의 공연 번호는 Redis 라우팅에만 사용하고 실제 소속을 검증한다.
			if (hint != null && !hint.equals(showOf(seatId))) {
				throw new BusinessException(ErrorCode.SEAT_NOT_FOUND);
			}
			return reserve.get();
		}
		finally {
			try {
				execute(performanceId, memberId, "release", request, seatId);
			}
			catch (BusinessException e) {
				// 이미 커밋된 예매 응답을 보존한다. 점유한 자리는 기한이 지나면 회수된다.
				log.warn("대기열 반환 실패 performanceId={}", performanceId, e);
			}
		}
	}

	private long execute(Long performanceId, Long memberId, String action, String request, Long seatId) {
		String key = "reservation:queue:{" + performanceId + "}:";
		try {
			return redis.execute(SCRIPT, List.of(key + "waiting", key + "heartbeat", key + "sequence",
					key + "active", key + "busy", key + "owner:" + memberId, key + "seat:" + seatId),
					action, memberId.toString(), Integer.toString(capacity),
					Long.toString(admission.toMillis()), Long.toString(heartbeat.toMillis()), request);
		}
		catch (DataAccessException e) {
			log.error("예매 대기열 오류 performanceId={}", performanceId, e);
			throw new BusinessException(ErrorCode.QUEUE_UNAVAILABLE);
		}
	}
}
