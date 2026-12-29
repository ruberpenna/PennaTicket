package com.example.ticketing.performance;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.example.ticketing.performance.SeatRepository.SeatState;
import jakarta.annotation.PreDestroy;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 결제 상태와 무관하게 커밋된 좌석 상태만 전달한다. 연결을 유지하는 동안 DB 커넥션을 잡지 않는다. */
@Component
@EnableScheduling
class SeatStream {

	private final SeatRepository seats;
	private final Set<Subscription> clients = ConcurrentHashMap.newKeySet();
	// refresh 스레드만 접근한다. 좌석이 그대로면 공연당 한 번만 비교한다.
	private final Map<Long, List<SeatState>> previous = new HashMap<>();

	SeatStream(SeatRepository seats) {
		this.seats = seats;
	}

	SseEmitter subscribe(Long performanceId) {
		Subscription client = new Subscription(performanceId);
		clients.add(client);
		client.emitter.onCompletion(client::close);
		client.emitter.onTimeout(client::close);
		client.emitter.onError(error -> client.close());
		client.writer.start();
		return client.emitter;
	}

	@Scheduled(fixedDelayString = "${ticketing.seats.stream.interval:1s}")
	void refresh() {
		if (clients.isEmpty()) {
			previous.clear();
			return;
		}
		// 조회 중 새로 연결된 구독자는 다음 조회부터 포함한다.
		var groups = clients.stream().collect(Collectors.groupingBy(client -> client.performanceId));
		if (groups.isEmpty()) {
			return;
		}
		var states = seats.findStates(List.copyOf(groups.keySet())).stream()
			.collect(Collectors.groupingBy(SeatState::performanceId));
		previous.keySet().retainAll(groups.keySet());
		groups.forEach((id, subscribers) -> {
			List<SeatState> current = states.getOrDefault(id, List.of());
			boolean changed = !current.equals(previous.put(id, current));
			for (Subscription client : subscribers) {
				if (changed || !client.started) {
					client.offer(current);
					client.started = true;
				}
			}
		});
	}

	@PreDestroy
	void shutdown() {
		clients.forEach(Subscription::close);
	}

	private final class Subscription {
		private final Long performanceId;
		private final SseEmitter emitter = new SseEmitter(TimeUnit.MINUTES.toMillis(30));
		private final ArrayBlockingQueue<List<SeatState>> pending = new ArrayBlockingQueue<>(1);
		private final Thread writer = Thread.ofVirtual().unstarted(this::write);
		private boolean started;

		Subscription(Long performanceId) {
			this.performanceId = performanceId;
		}

		void close() {
			clients.remove(this);
			writer.interrupt();
		}

		void offer(List<SeatState> states) {
			// 느린 클라이언트에는 최신 상태만 남긴다. 차이는 실제 전송한 상태와 비교한다.
			if (!pending.offer(states)) {
				pending.poll();
				pending.offer(states);
			}
		}

		void write() {
			Map<Long, SeatStatus> sent = new HashMap<>();
			boolean initial = true;
			long lastWrite = System.nanoTime();
			try {
				while (!Thread.currentThread().isInterrupted()) {
					List<SeatState> states = pending.poll(15, TimeUnit.SECONDS);
					if (states != null) {
						List<SeatState> delta = initial ? states
								: states.stream().filter(s -> sent.get(s.id()) != s.status()).toList();
						if (initial || !delta.isEmpty()) {
							emitter.send(SseEmitter.event().name(initial ? "snapshot" : "changes")
								.reconnectTime(3000).data(delta, MediaType.APPLICATION_JSON));
							delta.forEach(s -> sent.put(s.id(), s.status()));
							initial = false;
							lastWrite = System.nanoTime();
						}
					}
					if (System.nanoTime() - lastWrite >= TimeUnit.SECONDS.toNanos(15)) {
						emitter.send(SseEmitter.event().comment("keepalive"));
						lastWrite = System.nanoTime();
					}
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			catch (IOException | IllegalStateException disconnected) {
				// 컨테이너가 끊어진 연결의 비동기 요청을 종료한다.
			}
			finally {
				clients.remove(this);
			}
		}
	}
}
