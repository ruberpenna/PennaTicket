package com.example.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import com.example.ticketing.TestMembers;
import com.example.ticketing.member.MemberRepository;
import com.example.ticketing.performance.Performance;
import com.example.ticketing.performance.PerformanceRepository;
import com.example.ticketing.performance.Seat;
import com.example.ticketing.performance.SeatGrade;
import com.example.ticketing.performance.SeatRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

@SpringBootTest(properties = { "ticketing.reservation.queue.enabled=true", "ticketing.reservation.queue.capacity=1" })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReservationQueueTest {

	@Autowired
	MockMvcTester mvc;
	@Autowired
	ReservationQueue queue;
	@Autowired
	PerformanceRepository performances;
	@Autowired
	SeatRepository seats;
	@Autowired
	MemberRepository members;
	@Autowired
	StringRedisTemplate redis;

	private Long show;
	private Long seat;
	private Long user;
	private String url;

	@BeforeEach
	void setup() {
		Performance performance = performances.save(new Performance("대기열", "홀", LocalDateTime.now().plusDays(1)));
		show = performance.getId();
		seat = seats.save(new Seat(performance, "A", "1", SeatGrade.R, 1000)).getId();
		user = TestMembers.create(members);
		url = "/api/reservations/queue/" + show;
	}

	private MvcTestResult reserve() {
		return mvc.post().uri("/api/reservations").with(jwt().jwt(j -> j.subject(user.toString())))
			.contentType(MediaType.APPLICATION_JSON).content("{\"seatId\":" + seat + "}").exchange();
	}

	@Test
	void 입장한_회원만_한번_예매하고_다음_회원이_입장한다() {
		assertThat(mvc.post().uri(url)).hasStatus(HttpStatus.UNAUTHORIZED);
		assertThat(reserve()).hasStatus(HttpStatus.TOO_MANY_REQUESTS);
		var login = jwt().jwt(j -> j.subject(user.toString()));
		assertThat(mvc.post().uri(url).with(login)).hasStatusOk().bodyJson()
			.extractingPath("$.status").isEqualTo("ADMITTED");
		assertThat(queue.update(show, -1L, "join").position()).isOne();
		assertThat(reserve()).hasStatus(HttpStatus.CREATED);
		assertThat(reserve()).hasStatus(HttpStatus.TOO_MANY_REQUESTS);
		assertThat(queue.update(show, -1L, "status").status()).isEqualTo("ADMITTED");
	}

	@Test
	void 재등록은_순번을_보존하고_이탈하면_선착순으로_입장한다() {
		queue.update(show, user, "join");
		queue.update(show, -1L, "join");
		assertThat(queue.update(show, -2L, "join").position()).isEqualTo(2);
		assertThat(queue.update(show, -1L, "join").position()).isOne();
		var login = jwt().jwt(j -> j.subject(user.toString()));
		assertThat(mvc.delete().uri(url).with(login)).hasStatus(HttpStatus.NO_CONTENT);
		assertThat(mvc.get().uri(url).with(login)).hasStatusOk().bodyJson()
			.extractingPath("$.status").isEqualTo("ABSENT");
		assertThat(queue.update(show, -1L, "status").status()).isEqualTo("ADMITTED");
		assertThat(queue.update(show, -2L, "status").position()).isOne();
	}

	@Test
	void 만료된_입장권과_응답없는_대기자를_제외한다() {
		queue.update(show, user, "join");
		queue.update(show, -1L, "join");
		queue.update(show, -2L, "join");
		String prefix = "reservation:queue:{" + show + "}:";
		redis.opsForZSet().add(prefix + "active", user.toString(), 1);
		redis.opsForZSet().add(prefix + "heartbeat", "-1", 1);
		assertThat(reserve()).hasStatus(HttpStatus.TOO_MANY_REQUESTS);
		assertThat(queue.update(show, -1L, "status").status()).isEqualTo("ABSENT");
		assertThat(queue.update(show, -2L, "status").remainingMs()).isPositive();
	}

	@Test
	void 다른_공연과_다른_회원의_입장권은_사용할_수_없다() {
		Long other = performances.save(new Performance("다른 공연", "홀", LocalDateTime.now().plusDays(2))).getId();
		queue.update(other, user, "join");
		queue.update(show, -1L, "join");
		assertThat(queue.update(show, user, "join").status()).isEqualTo("WAITING");
		assertThat(reserve()).hasStatus(HttpStatus.TOO_MANY_REQUESTS);
	}

	@Test
	void 예매_처리_중에는_자리를_유지하고_거절돼도_다음_회원에게_넘긴다() {
		queue.update(show, user, "join");
		queue.update(show, -1L, "join");
		queue.withAdmission(seat, user, () -> {
			assertThat(queue.update(show, -1L, "status").position()).isOne();
			assertThat(queue.update(show, user, "join").status()).isEqualTo("ABSENT");
			return new ReservationResult.Rejected(seat, "이미 예매된 좌석");
		});
		assertThat(queue.update(show, -1L, "status").status()).isEqualTo("ADMITTED");
	}

	@Test
	void 동시_예매_요청은_하나만_통과한다() throws Exception {
		queue.update(show, user, "join");
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			Callable<Integer> attempt = () -> reserve().getResponse().getStatus();
			int successes = 0;
			for (var response : pool.invokeAll(Collections.nCopies(10, attempt))) {
				int code = response.get();
				assertThat(code).isIn(201, 429);
				if (code == 201) {
					successes++;
				}
			}
			assertThat(successes).isOne();
		}
	}
}
