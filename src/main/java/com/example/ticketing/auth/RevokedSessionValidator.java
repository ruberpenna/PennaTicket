package com.example.ticketing.auth;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/**
 * 서명과 만료 검사를 통과한 액세스 토큰이라도, 로그아웃한 세션의 것이면 거절한다(401).
 * JWT는 서버에 상태가 없어서 원래 취소할 수 없다. 그래서 "취소한 것만" Redis에 짧게 적어 두고 비교한다.
 */
@Component
class RevokedSessionValidator implements OAuth2TokenValidator<Jwt> {

	private static final OAuth2Error LOGGED_OUT = new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "Logged out", null);

	private final LoginSessionStore sessions;

	RevokedSessionValidator(LoginSessionStore sessions) {
		this.sessions = sessions;
	}

	@Override
	public OAuth2TokenValidatorResult validate(Jwt token) {
		String sessionId = token.getClaimAsString(AuthService.SESSION_CLAIM);
		return (sessionId != null && sessions.isRevoked(sessionId)) ? OAuth2TokenValidatorResult.failure(LOGGED_OUT)
				: OAuth2TokenValidatorResult.success();
	}

}
