package com.example.ticketing.reservation;

import com.example.ticketing.auth.CurrentMemberId;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reservations/queue/{performanceId}")
public class ReservationQueueController {

	private final ReservationQueue queue;

	public ReservationQueueController(ReservationQueue queue) {
		this.queue = queue;
	}

	@PostMapping
	ReservationQueue.Status join(@PathVariable Long performanceId, @CurrentMemberId Long memberId) {
		return queue.update(performanceId, memberId, "join");
	}

	@GetMapping
	ReservationQueue.Status status(@PathVariable Long performanceId, @CurrentMemberId Long memberId) {
		return queue.update(performanceId, memberId, "status");
	}

	@DeleteMapping
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void leave(@PathVariable Long performanceId, @CurrentMemberId Long memberId) {
		queue.update(performanceId, memberId, "leave");
	}
}
