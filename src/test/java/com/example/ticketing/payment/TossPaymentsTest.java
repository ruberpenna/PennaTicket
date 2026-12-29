package com.example.ticketing.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.LocalDateTime;

import com.example.ticketing.TestMembers;
import com.example.ticketing.member.MemberRepository;
import com.example.ticketing.performance.Performance;
import com.example.ticketing.performance.PerformanceRepository;
import com.example.ticketing.performance.Seat;
import com.example.ticketing.performance.SeatGrade;
import com.example.ticketing.performance.SeatRepository;
import com.example.ticketing.reservation.PaymentReconciler;
import com.example.ticketing.reservation.ReservationRepository;
import com.example.ticketing.reservation.ReservationResult.Reserved;
import com.example.ticketing.reservation.ReservationService;
import com.example.ticketing.reservation.ReservationStatus;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.web.client.RestClient;

@SpringBootTest(properties = "spring.kafka.listener.auto-startup=false")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TossPaymentsTest {

	private static final String API = "https://api.tosspayments.com/v1/payments";
	private static MockRestServiceServer pg;

	@TestBean
	TossPayments toss;

	static TossPayments toss() {
		var builder = RestClient.builder();
		pg = MockRestServiceServer.bindTo(builder).build();
		return new TossPayments(true, "test_ck_fixture", "test_sk_fixture", builder);
	}

	@Autowired
	MockMvcTester mvc;
	@Autowired
	ReservationService reservations;
	@Autowired
	ReservationRepository repository;
	@Autowired
	PerformanceRepository performances;
	@Autowired
	SeatRepository seats;
	@Autowired
	MemberRepository members;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	PaymentReconciler reconciler;

	private Long id;
	private Long member;
	private String path;
	private String order;

	@BeforeEach
	void setup() throws Exception {
		pg.reset();
		var show = performances.save(new Performance("토스", "홀", LocalDateTime.now().plusDays(1)));
		var seat = seats.save(new Seat(show, "A", "1", SeatGrade.R, 12000));
		member = TestMembers.create(members);
		id = ((Reserved) reservations.reserve(seat.getId(), member)).reservationId();
		path = "/api/reservations/" + id;
		var result = mvc.post().uri(path + "/toss/checkout").with(jwt().jwt(j -> j.subject(member.toString()))).exchange();
		assertThat(result).hasStatusOk();
		order = JsonPath.read(result.getResponse().getContentAsString(), "$.orderId");
		assertThat(order).startsWith("penna-");
	}

	@AfterEach
	void verify() {
		pg.verify();
	}

	private String response(String status, int amount) {
		return """
				{"orderId":"%s","paymentKey":"payment_1","status":"%s","currency":"KRW",
				 "totalAmount":%d,"approvedAt":"2026-12-01T10:00:00+09:00","balanceAmount":%d,"extra":true}
				""".formatted(order, status, amount, status.equals("CANCELED") ? 0 : amount);
	}

	private String body(String orderId, int amount) {
		return """
				{"paymentKey":"payment_1","orderId":"%s","amount":%d}
				""".formatted(orderId, amount);
	}

	private MvcTestResult confirm(Long user, String orderId, int amount) {
		return mvc.post().uri(path + "/toss/confirm").with(jwt().jwt(j -> j.subject(user.toString())))
			.contentType(MediaType.APPLICATION_JSON).content(body(orderId, amount)).exchange();
	}

	private void approval(int amount) {
		pg.expect(requestTo(API + "/confirm")).andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", "Basic dGVzdF9za19maXh0dXJlOg=="))
			.andExpect(header("Idempotency-Key", order)).andExpect(content().json(body(order, 12000)))
			.andRespond(withSuccess(response("DONE", amount), MediaType.APPLICATION_JSON));
	}

	@Test
	void 승인_후_전액_환불한다() {
		approval(12000);
		pg.expect(requestTo(API + "/payment_1/cancel")).andExpect(method(HttpMethod.POST))
			.andExpect(header("Idempotency-Key", "refund-" + order))
			.andRespond(withSuccess(response("CANCELED", 12000), MediaType.APPLICATION_JSON));
		assertThat(confirm(member, order, 12000)).hasStatusOk();
		assertThat(repository.findById(id).orElseThrow().getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
		assertThat(mvc.delete().uri(path).with(jwt().jwt(j -> j.subject(member.toString()))))
			.hasStatus(HttpStatus.NO_CONTENT);
		assertThat(repository.findById(id).orElseThrow().getStatus()).isEqualTo(ReservationStatus.CANCELLED);
	}

	@Test
	void 금액_주문번호_소유자_불일치와_모의결제_우회를_차단한다() {
		assertThat(confirm(member, order, 1)).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(confirm(member, "penna-other", 12000)).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(confirm(member + 1, order, 12000)).hasStatus(HttpStatus.FORBIDDEN);
		assertThat(mvc.post().uri(path + "/payment").with(jwt().jwt(j -> j.subject(member.toString())))
			.contentType(MediaType.APPLICATION_JSON).content("{\"paymentToken\":\"tok_success\"}"))
			.hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(repository.findById(id).orElseThrow().getPaymentRequestedAt()).isNull();
	}

	@Test
	void 잘못된_승인_응답은_확정하지_않고_주문조회로_복구한다() {
		approval(1);
		pg.expect(requestTo(API + "/orders/" + order)).andExpect(method(HttpMethod.GET))
			.andRespond(withSuccess(response("DONE", 12000), MediaType.APPLICATION_JSON));
		assertThat(confirm(member, order, 12000)).hasStatus(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(repository.findById(id).orElseThrow().getStatus()).isEqualTo(ReservationStatus.PENDING);
		jdbc.update("update reservation set payment_requested_at = timestamp '1999-01-01' where id = ?", id);
		ReflectionTestUtils.invokeMethod(reconciler, "reconcileRequestedBefore", LocalDateTime.of(1999, 1, 2, 0, 0));
		assertThat(repository.findById(id).orElseThrow().getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
	}

	@Test
	void 처리중인_결제는_거절로_간주하지_않는다() {
		pg.expect(requestTo(API + "/orders/" + order))
			.andRespond(withSuccess(response("IN_PROGRESS", 12000), MediaType.APPLICATION_JSON));
		assertThatThrownBy(() -> toss.find(order)).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void 브라우저에_시크릿을_노출하지_않고_라이브키는_거부한다() throws Exception {
		var config = mvc.get().uri("/api/reservations/payment-config")
			.with(jwt().jwt(j -> j.subject(member.toString()))).exchange();
		assertThat(config.getResponse().getContentAsString()).contains("test_ck_fixture").doesNotContain("test_sk");
		assertThatThrownBy(() -> new TossPayments(true, "test_ck_fixture", "live_sk_invalid"))
			.isInstanceOf(IllegalArgumentException.class);
	}
}
