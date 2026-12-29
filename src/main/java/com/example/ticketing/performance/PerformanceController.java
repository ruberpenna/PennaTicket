package com.example.ticketing.performance;

import java.util.List;

import com.example.ticketing.performance.PerformanceDtos.PerformanceResponse;
import com.example.ticketing.performance.PerformanceDtos.SeatResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Tag(name = "공연 조회")
@RestController
@RequestMapping("/api/performances")
public class PerformanceController {

	private final PerformanceService performanceService;
	private final SeatStream stream;

	public PerformanceController(PerformanceService performanceService, SeatStream stream) {
		this.performanceService = performanceService;
		this.stream = stream;
	}

	@Operation(summary = "공연별 좌석 현황 구독 (snapshot, changes)")
	@GetMapping(value = "/{performanceId}/seats/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	ResponseEntity<SseEmitter> subscribe(@PathVariable Long performanceId) {
		performanceService.findById(performanceId);
		return ResponseEntity.ok()
			.header("Cache-Control", "no-cache, no-transform")
			.header("X-Accel-Buffering", "no")
			.body(stream.subscribe(performanceId));
	}

	@Operation(summary = "공연 목록")
	@GetMapping
	List<PerformanceResponse> list() {
		return performanceService.findAll();
	}

	@Operation(summary = "공연 상세")
	@GetMapping("/{performanceId}")
	PerformanceResponse detail(@PathVariable Long performanceId) {
		return performanceService.findById(performanceId);
	}

	@Operation(summary = "공연 좌석 목록")
	@GetMapping("/{performanceId}/seats")
	List<SeatResponse> seats(@PathVariable Long performanceId) {
		return performanceService.findSeats(performanceId);
	}

}
