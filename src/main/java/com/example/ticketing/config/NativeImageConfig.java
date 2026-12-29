package com.example.ticketing.config;

import com.example.ticketing.mockpg.MockPgController;
import com.example.ticketing.payment.PaymentClient;
import com.example.ticketing.payment.TossPayments;
import com.example.ticketing.performance.SeatRepository.SeatState;
import com.example.ticketing.reservation.ReservationEvent;
import com.example.ticketing.reservation.ReservationResult;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimAccessor;

/**
 * GraalVM 네이티브 이미지용 힌트. JVM으로 실행할 때는 아무 일도 하지 않는다.
 *
 * 네이티브 이미지는 빌드할 때 쓰이는 코드만 남기므로, 리플렉션으로 접근하는 타입은 미리 알려 줘야 한다.
 * 컨트롤러의 파라미터와 반환 타입은 Spring이 알아서 찾는다. 여기에는 선언만 봐서는 알 수 없는 것만 적는다.
 * - ResponseEntity&lt;?&gt; 로 돌려주는 JSON 본문, PG 오류 본문, Kafka로 주고받는 이벤트
 * - &#64;CurrentMemberId의 SpEL 식이 부르는 메서드
 */
@Configuration(proxyBeanMethods = false)
@RegisterReflectionForBinding({ TossPayments.Payment.class, SeatState.class, ReservationResult.Reserved.class, ReservationEvent.Confirmed.class,
		ReservationEvent.Cancelled.class, PaymentClient.PgError.class, MockPgController.ApproveResponse.class,
		MockPgController.CancelResponse.class, MockPgController.StatusResponse.class,
		MockPgController.ErrorResponse.class })
@ImportRuntimeHints(NativeImageConfig.CurrentMemberIdHints.class)
public class NativeImageConfig {

	/** T(java.lang.Long).valueOf(subject) */
	static class CurrentMemberIdHints implements RuntimeHintsRegistrar {

		@Override
		public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
			hints.resources().registerPattern("reservation-queue.lua");
			hints.reflection()
				.registerType(Long.class, MemberCategory.INVOKE_PUBLIC_METHODS)
				.registerType(Jwt.class, MemberCategory.INVOKE_PUBLIC_METHODS)
				.registerType(JwtClaimAccessor.class, MemberCategory.INVOKE_PUBLIC_METHODS);
		}

	}

}
