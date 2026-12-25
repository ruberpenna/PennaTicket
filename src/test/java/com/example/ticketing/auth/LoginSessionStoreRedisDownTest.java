package com.example.ticketing.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ServerSocket;
import java.time.Duration;

import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.config.JwtProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Redis가 꺼졌을 때: 이미 로그인한 사람은 계속 쓰고, 새 로그인/재발급은 503. 스프링 없이 닫힌 포트에 연결해 재현한다. */
class LoginSessionStoreRedisDownTest {

	private LettuceConnectionFactory connectionFactory;

	private LoginSessionStore sessions;

	@BeforeEach
	void 아무도_듣지_않는_포트에_연결한다() throws Exception {
		int closedPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			closedPort = socket.getLocalPort();
		}
		connectionFactory = new LettuceConnectionFactory("localhost", closedPort);
		connectionFactory.afterPropertiesSet();
		connectionFactory.start();
		sessions = new LoginSessionStore(new StringRedisTemplate(connectionFactory),
				new JwtProperties("", Duration.ofMinutes(30), Duration.ofDays(14), "ticketing"));
	}

	@AfterEach
	void 연결을_정리한다() {
		connectionFactory.destroy();
	}

	@Test
	void 로그인한_사용자의_요청은_막지_않는다() {
		assertThat(sessions.isRevoked("any-session")).isFalse();
	}

	@Test
	void 로그인과_재발급은_503으로_알려_준다() {
		assertUnavailable(() -> sessions.create(1L));
		assertUnavailable(() -> sessions.findMemberId("key.secret"));
		assertUnavailable(() -> sessions.rotate("key.secret"));
		assertUnavailable(() -> sessions.logout("key.secret"));
	}

	private static void assertUnavailable(Runnable action) {
		assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.LOGIN_UNAVAILABLE));
	}

}
