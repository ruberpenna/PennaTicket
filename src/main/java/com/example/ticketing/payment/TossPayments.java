package com.example.ticketing.payment;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import com.example.ticketing.payment.PaymentClient.ApproveResponse;
import com.example.ticketing.payment.PaymentClient.PaymentStatusResponse;
import com.example.ticketing.payment.PaymentClient.PgError;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/** 테스트 전용. 키를 보내는 호스트를 모의 PG의 주소 설정과 분리한다. */
@Component
public class TossPayments {

	private final String clientKey;
	private final RestClient api;

	@Autowired
	public TossPayments(@Value("${ticketing.toss.enabled:false}") boolean enabled,
			@Value("${ticketing.toss.client-key:}") String clientKey,
			@Value("${ticketing.toss.secret-key:}") String secretKey) {
		this(enabled, clientKey, secretKey, builder());
	}

	private static RestClient.Builder builder() {
		var http = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
		var factory = new JdkClientHttpRequestFactory(http);
		factory.setReadTimeout(Duration.ofSeconds(12));
		return RestClient.builder().requestFactory(factory);
	}

	TossPayments(boolean enabled, String clientKey, String secretKey, RestClient.Builder builder) {
		if (enabled && (!clientKey.startsWith("test_ck_") || !secretKey.startsWith("test_sk_")
				|| clientKey.length() <= 8 || secretKey.length() <= 8)) {
			throw new IllegalArgumentException("토스페이먼츠 API 개별 연동 테스트 키가 필요합니다.");
		}
		this.clientKey = enabled ? clientKey : "";
		this.api = enabled ? builder.baseUrl("https://api.tosspayments.com/v1/payments")
			.defaultHeaders(headers -> headers.setBasicAuth(secretKey, "")).build() : null;
	}

	public boolean enabled() {
		return api != null;
	}

	public String clientKey() {
		return clientKey;
	}

	private RestClient client() {
		if (!enabled()) {
			throw new IllegalStateException("토스 테스트 결제가 비활성화되었습니다.");
		}
		return api;
	}

	public record Payment(String paymentKey, String orderId, long totalAmount, String currency, String status,
			OffsetDateTime approvedAt, Long balanceAmount) {
	}

	private Payment verify(Payment payment, String orderId) {
		if (payment == null || !orderId.equals(payment.orderId()) || !"KRW".equals(payment.currency())
				|| payment.paymentKey() == null || payment.paymentKey().isBlank() || payment.status() == null) {
			throw new IllegalStateException("토스 결제 응답이 주문과 일치하지 않습니다.");
		}
		return payment;
	}

	ApproveResponse confirm(String orderId, long amount, String key) {
		Payment payment = verify(client().post().uri("/confirm").header("Idempotency-Key", orderId)
			.body(Map.of("orderId", orderId, "amount", amount, "paymentKey", key))
			.retrieve().body(Payment.class), orderId);
		if (!"DONE".equals(payment.status()) || !key.equals(payment.paymentKey())
				|| payment.totalAmount() != amount || payment.approvedAt() == null) {
			throw new IllegalStateException("토스 결제 승인을 확인할 수 없습니다.");
		}
		return new ApproveResponse(key, orderId, amount, payment.approvedAt().toLocalDateTime());
	}

	Optional<PaymentStatusResponse> find(String orderId) {
		Payment payment;
		try {
			payment = verify(client().get().uri("/orders/{id}", orderId).retrieve().body(Payment.class), orderId);
		}
		catch (HttpClientErrorException.NotFound e) {
			PgError error = e.getResponseBodyAs(PgError.class);
			if (error != null && "NOT_FOUND_PAYMENT".equals(error.code())) {
				return Optional.empty();
			}
			throw e;
		}
		String status = switch (payment.status()) {
			case "DONE" -> "APPROVED";
			case "CANCELED" -> {
				if (!Long.valueOf(0).equals(payment.balanceAmount())) {
					throw new IllegalStateException("환불 잔액이 남아 있습니다.");
				}
				yield "CANCELLED";
			}
			case "ABORTED", "EXPIRED" -> "DECLINED";
			default -> throw new IllegalStateException("아직 결제 결과를 확정할 수 없습니다.");
		};
		return Optional.of(new PaymentStatusResponse(payment.paymentKey(), orderId, payment.totalAmount(), status));
	}

	void cancel(String orderId, String key) {
		Payment payment = verify(client().post().uri("/{key}/cancel", key)
			.header("Idempotency-Key", "refund-" + orderId).body(Map.of("cancelReason", "예매 취소"))
			.retrieve().body(Payment.class), orderId);
		if (!key.equals(payment.paymentKey()) || !"CANCELED".equals(payment.status())
				|| !Long.valueOf(0).equals(payment.balanceAmount())) {
			throw new IllegalStateException("토스 전액 환불을 확인할 수 없습니다.");
		}
	}
}
