package com.example.ticketing.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.example.ticketing.TestMembers;
import com.example.ticketing.member.MemberRepository;
import com.example.ticketing.reservation.ReservationResult.Reserved;
import com.example.ticketing.reservation.ReservationService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "ticketing.seats.stream.interval=100ms", "spring.kafka.listener.auto-startup=false" })
@ActiveProfiles("test")
class SeatStreamTest {

	@LocalServerPort
	int port;
	@Autowired
	PerformanceRepository performances;
	@Autowired
	SeatRepository seats;
	@Autowired
	MemberRepository members;
	@Autowired
	ReservationService reservations;
	@Autowired
	TransactionTemplate transactions;

	private final HttpClient client = HttpClient.newHttpClient();
	private Long show;
	private Long seat;
	private Long member;

	@BeforeEach
	void setup() {
		Performance performance = performances.save(new Performance("SSE", "홀", LocalDateTime.now().plusDays(1)));
		show = performance.getId();
		seat = seats.save(new Seat(performance, "A", "1", SeatGrade.R, 1000)).getId();
		seats.save(new Seat(performance, "A", "2", SeatGrade.R, 1000));
		member = TestMembers.create(members);
	}

	@AfterEach
	void stop() {
		client.shutdownNow();
	}

	@Test
	void 두_구독자가_예매와_취소를_받고_재연결은_최신_상태로_시작한다() throws Exception {
		try (var first = connect(); var second = connect()) {
			assertEvent(first, "snapshot", "AVAILABLE", 2);
			assertEvent(second, "snapshot", "AVAILABLE", 2);
			Reserved result = (Reserved) reservations.reserve(seat, member);
			assertEvent(first, "changes", "RESERVED", 1);
			assertEvent(second, "changes", "RESERVED", 1);
			try (var again = connect()) {
				assertEvent(again, "snapshot", "RESERVED", 2);
			}
			reservations.cancel(result.reservationId(), member, null);
			assertEvent(first, "changes", "AVAILABLE", 1);
			assertEvent(second, "changes", "AVAILABLE", 1);
		}
	}

	@Test
	void 다른_공연과_롤백된_변경을_보내지_않는다() throws Exception {
		Performance other = performances.save(new Performance("다른 공연", "홀", LocalDateTime.now().plusDays(2)));
		Seat another = seats.save(new Seat(other, "B", "1", SeatGrade.R, 1000));
		try (var reader = connect()) {
			assertEvent(reader, "snapshot", "AVAILABLE", 2);
			reservations.reserve(another.getId(), member);
			transactions.executeWithoutResult(tx -> {
				seats.findByIdForUpdate(seat).orElseThrow().reserve();
				seats.flush();
				tx.setRollbackOnly();
			});
			Thread.sleep(350);
			Reserved result = (Reserved) reservations.reserve(seat, member);
			assertEvent(reader, "changes", "RESERVED", 1);
			assertThat(reservations.expire(result.reservationId(), LocalDateTime.now().plusMinutes(1))).isTrue();
			assertEvent(reader, "changes", "AVAILABLE", 1);
		}
	}

	@Test
	void 없는_공연은_연결하지_않는다() throws Exception {
		var response = request(-1L);
		try (var body = response.body()) {
			assertThat(response.statusCode()).isEqualTo(404);
			assertThat(new String(body.readAllBytes(), StandardCharsets.UTF_8)).contains("PERFORMANCE_NOT_FOUND");
		}
	}

	private HttpResponse<InputStream> request(Long id) throws Exception {
		URI uri = URI.create("http://127.0.0.1:" + port + "/api/performances/" + id + "/seats/stream");
		HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15))
			.header("Accept", "text/event-stream").build();
		return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
	}

	private BufferedReader connect() throws Exception {
		var response = request(show);
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("content-type").orElseThrow()).startsWith("text/event-stream");
		return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
	}

	private void assertEvent(BufferedReader reader, String event, String status, int count) throws Exception {
		String data = CompletableFuture.supplyAsync(() -> {
			var lines = reader.lines().filter(line -> line.startsWith("event:") || line.startsWith("data:"))
				.limit(2).toList();
			assertThat(lines.getFirst()).isEqualTo("event:" + event);
			return lines.getLast().substring(5);
		}).get(10, TimeUnit.SECONDS);
		var json = JsonPath.parse(data);
		assertThat(json.read("$.length()", Integer.class)).isEqualTo(count);
		assertThat(json.read("$[0].id", Long.class)).isEqualTo(seat);
		assertThat(json.read("$[0].performanceId", Long.class)).isEqualTo(show);
		assertThat(json.read("$[0].status", String.class)).isEqualTo(status);
		assertThat(data).doesNotContain("memberId", "reservationId", "paymentKey");
	}
}
