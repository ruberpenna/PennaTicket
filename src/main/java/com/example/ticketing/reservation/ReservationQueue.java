package com.example.ticketing.reservation;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.performance.PerformanceRepository;
import com.example.ticketing.performance.SeatRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

@Service
public class ReservationQueue {

	private static final Logger log = LoggerFactory.getLogger(ReservationQueue.class);
	private static final RedisScript<Long> SCRIPT = RedisScript.of(
			new ClassPathResource("reservation-queue.lua"), Long.class);

	private final StringRedisTemplate redis;
	private final PerformanceRepository performances;
	private final SeatRepository seats;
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

	Status update(Long performanceId, Long memberId, String action) {
		if (!enabled) {
			return new Status("DISABLED", 0, 0);
		}
		if (action.equals("join") && !performances.existsById(performanceId)) {
			throw new BusinessException(ErrorCode.PERFORMANCE_NOT_FOUND);
		}
		long result = execute(performanceId, memberId, action, "");
		if (result < 0) {
			return new Status("ADMITTED", 0, -result);
		}
		return new Status(result == 0 ? "ABSENT" : "WAITING", result, 0);
	}

	ReservationResult withAdmission(Long seatId, Long memberId, Supplier<ReservationResult> reserve) {
		if (!enabled) {
			return reserve.get();
		}
		Long performanceId = seats.findPerformanceId(seatId)
			.orElseThrow(() -> new BusinessException(ErrorCode.SEAT_NOT_FOUND));
		String request = UUID.randomUUID().toString();
		if (execute(performanceId, memberId, "claim", request) != 1) {
			throw new BusinessException(ErrorCode.QUEUE_REQUIRED);
		}
		try {
			return reserve.get();
		}
		finally {
			try {
				execute(performanceId, memberId, "release", request);
			}
			catch (BusinessException e) {
				// 이미 커밋된 예매 응답을 보존한다. 점유한 자리는 기한이 지나면 회수된다.
				log.warn("대기열 반환 실패 performanceId={}", performanceId, e);
			}
		}
	}

	private long execute(Long performanceId, Long memberId, String action, String request) {
		String key = "reservation:queue:{" + performanceId + "}:";
		try {
			return redis.execute(SCRIPT, List.of(key + "waiting", key + "heartbeat", key + "sequence",
					key + "active", key + "busy", key + "owner:" + memberId), action, memberId.toString(), Integer.toString(capacity),
					Long.toString(admission.toMillis()), Long.toString(heartbeat.toMillis()), request);
		}
		catch (DataAccessException e) {
			log.error("예매 대기열 오류 performanceId={}", performanceId, e);
			throw new BusinessException(ErrorCode.QUEUE_UNAVAILABLE);
		}
	}
}
