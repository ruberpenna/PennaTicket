package com.example.ticketing.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.config.JwtProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * 로그인 한 번 = 세션 하나. Redis에 이렇게 저장한다 (TTL이 지나면 저절로 사라진다).
 * <pre>
 * auth:session:{sid}  → { memberId, tokenHash }   TTL = 리프레시 토큰 유효 기간
 * auth:revoked:{sid}  → "1"                       TTL = 액세스 토큰 유효 기간 (로그아웃한 세션)
 * </pre>
 *
 * 리프레시 토큰은 "{sid}.{임의 값}"이고, 재발급할 때마다 임의 값을 새로 만든다(회전).
 * 세션은 있는데 값이 다르면 "이미 쓴 토큰이 다시 온 것"이다. 진짜 사용자와 훔친 사람 중 누가 먼저 썼는지
 * 알 수 없으므로 세션을 통째로 끊는다. 둘 다 다시 로그인해야 하고, 훔친 사람은 비밀번호를 모른다.
 *
 * Redis에는 토큰 원문이 아니라 SHA-256 해시만 둔다. Redis가 유출돼도 토큰을 만들어 낼 수 없다.
 * (비밀번호와 달리 256비트 임의 값이라 bcrypt처럼 느린 해시는 필요 없다)
 */
@Component
public class LoginSessionStore {

	private static final Logger log = LoggerFactory.getLogger(LoginSessionStore.class);

	private static final String SESSION = "auth:session:";

	private static final String REVOKED = "auth:revoked:";

	private static final String REUSED = "REUSED";

	/**
	 * 비교와 교체를 한 번에(원자적으로) 한다. 같은 토큰으로 동시에 두 번 요청해도 한쪽만 성공한다.
	 * 결과: 회원 id = 성공, REUSED = 이미 쓴 토큰(세션 삭제 + 차단), 없음(nil) = 만료되거나 로그아웃한 세션
	 */
	private static final RedisScript<String> ROTATE_SCRIPT = new DefaultRedisScript<>("""
			local current = redis.call('hget', KEYS[1], 'tokenHash')
			if not current then
			  return nil
			end
			if current ~= ARGV[1] then
			  redis.call('del', KEYS[1])
			  redis.call('set', KEYS[2], '1', 'PX', ARGV[4])
			  return 'REUSED'
			end
			redis.call('hset', KEYS[1], 'tokenHash', ARGV[2])
			redis.call('pexpire', KEYS[1], ARGV[3])
			return redis.call('hget', KEYS[1], 'memberId')
			""", String.class);

	private static final RedisScript<Long> CREATE_SCRIPT = new DefaultRedisScript<>("""
			redis.call('hset', KEYS[1], 'memberId', ARGV[1], 'tokenHash', ARGV[2])
			return redis.call('pexpire', KEYS[1], ARGV[3])
			""", Long.class);

	/** 현재 토큰을 가진 사람만 로그아웃할 수 있다. */
	private static final RedisScript<Long> LOGOUT_SCRIPT = new DefaultRedisScript<>("""
			if redis.call('hget', KEYS[1], 'tokenHash') ~= ARGV[1] then
			  return 0
			end
			redis.call('del', KEYS[1])
			redis.call('set', KEYS[2], '1', 'PX', ARGV[2])
			return 1
			""", Long.class);

	private final StringRedisTemplate redis;
	private final Duration refreshExpiry;
	private final Duration accessExpiry;
	private final SecureRandom random = new SecureRandom();

	public LoginSessionStore(StringRedisTemplate redis, JwtProperties jwtProperties) {
		this.redis = redis;
		this.refreshExpiry = jwtProperties.refreshExpiry();
		this.accessExpiry = jwtProperties.expiry();
	}

	/** @param sessionId 액세스 토큰의 sid 클레임에도 넣어, 로그아웃할 때 함께 막는다 */
	public record IssuedSession(String sessionId, Long memberId, String refreshToken) {
	}

	private record RefreshToken(String sessionId, String secret) {

		static RefreshToken parse(String value) {
			int dot = value.indexOf('.');
			if (dot <= 0 || dot == value.length() - 1) {
				throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
			}
			return new RefreshToken(value.substring(0, dot), value.substring(dot + 1));
		}

		String value() {
			return sessionId + "." + secret;
		}

	}

	public IssuedSession create(Long memberId) {
		RefreshToken token = new RefreshToken(UUID.randomUUID().toString(), newSecret());
		call(() -> redis.execute(CREATE_SCRIPT, List.of(SESSION + token.sessionId()), memberId.toString(),
				hash(token.secret()), millis(refreshExpiry)));
		return new IssuedSession(token.sessionId(), memberId, token.value());
	}

	/** 리프레시 토큰을 새것으로 바꾼다. 예전 토큰은 그 순간 못 쓰게 된다. */
	public IssuedSession rotate(String refreshToken) {
		RefreshToken old = RefreshToken.parse(refreshToken);
		RefreshToken next = new RefreshToken(old.sessionId(), newSecret());

		String result = call(() -> redis.execute(ROTATE_SCRIPT, keys(old.sessionId()), hash(old.secret()),
				hash(next.secret()), millis(refreshExpiry), millis(accessExpiry)));
		if (REUSED.equals(result)) {
			log.warn("이미 쓴 리프레시 토큰이 다시 사용됨 → 세션 종료 sid={}", old.sessionId());
		}
		if (result == null || REUSED.equals(result)) {
			throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
		}
		return new IssuedSession(next.sessionId(), Long.valueOf(result), next.value());
	}

	/** 이미 로그아웃했거나 만료된 토큰이면 아무 일도 하지 않는다 (여러 번 불러도 결과가 같다). */
	public void logout(String refreshToken) {
		RefreshToken token = RefreshToken.parse(refreshToken);
		call(() -> redis.execute(LOGOUT_SCRIPT, keys(token.sessionId()), hash(token.secret()), millis(accessExpiry)));
	}

	/**
	 * 로그아웃한 세션인지. 로그인한 사용자의 모든 요청에서 불린다.
	 * Redis가 죽으면 "아니오"로 보고 통과시킨다. 막으면 Redis 장애 = 전체 서비스 장애가 되기 때문이다.
	 * 대신 그동안은 로그아웃한 액세스 토큰이 만료(최대 30분)까지 살아 있을 수 있다.
	 */
	public boolean isRevoked(String sessionId) {
		try {
			return Boolean.TRUE.equals(redis.hasKey(REVOKED + sessionId));
		}
		catch (DataAccessException e) {
			log.warn("로그아웃 여부 확인 실패 (Redis) → 통과시킴: {}", e.getMessage());
			return false;
		}
	}

	private static List<String> keys(String sessionId) {
		return List.of(SESSION + sessionId, REVOKED + sessionId);
	}

	private static <T> T call(Supplier<T> redisCall) {
		try {
			return redisCall.get();
		}
		catch (DataAccessException e) {
			log.error("로그인 세션 저장소(Redis) 오류", e);
			throw new BusinessException(ErrorCode.LOGIN_UNAVAILABLE);
		}
	}

	private String newSecret() {
		byte[] bytes = new byte[32];
		random.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static String hash(String secret) {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e); // 모든 Java 구현이 SHA-256을 지원한다
		}
	}

	private static String millis(Duration duration) {
		return String.valueOf(duration.toMillis());
	}

}
