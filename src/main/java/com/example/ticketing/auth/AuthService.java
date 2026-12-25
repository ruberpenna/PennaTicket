package com.example.ticketing.auth;

import java.time.Instant;
import java.util.List;

import com.example.ticketing.auth.AuthDtos.LoginRequest;
import com.example.ticketing.auth.AuthDtos.MemberResponse;
import com.example.ticketing.auth.AuthDtos.SignupRequest;
import com.example.ticketing.auth.AuthDtos.TokenResponse;
import com.example.ticketing.auth.LoginSessionStore.IssuedSession;
import com.example.ticketing.common.BusinessException;
import com.example.ticketing.common.ErrorCode;
import com.example.ticketing.config.JwtConfig;
import com.example.ticketing.config.JwtProperties;
import com.example.ticketing.member.Member;
import com.example.ticketing.member.MemberRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class AuthService {

	/** 어느 로그인에서 나온 토큰인지. 로그아웃하면 이 값으로 액세스 토큰을 막는다. */
	static final String SESSION_CLAIM = "sid";

	private final MemberRepository memberRepository;
	private final PasswordEncoder passwordEncoder;
	private final JwtEncoder jwtEncoder;
	private final JwtProperties jwtProperties;
	private final LoginSessionStore sessions;

	public AuthService(MemberRepository memberRepository, PasswordEncoder passwordEncoder, JwtEncoder jwtEncoder,
			JwtProperties jwtProperties, LoginSessionStore sessions) {
		this.memberRepository = memberRepository;
		this.passwordEncoder = passwordEncoder;
		this.jwtEncoder = jwtEncoder;
		this.jwtProperties = jwtProperties;
		this.sessions = sessions;
	}

	@Transactional
	public MemberResponse signup(SignupRequest request) {
		if (memberRepository.existsByEmail(request.email())) {
			throw new BusinessException(ErrorCode.DUPLICATE_EMAIL);
		}
		Member member = new Member(request.email(), passwordEncoder.encode(request.password()), request.name());
		return MemberResponse.from(memberRepository.save(member));
	}

	public TokenResponse login(LoginRequest request) {
		// 이메일이 없는 경우와 비밀번호가 틀린 경우를 같은 에러로 돌려준다 (가입 여부를 노출하지 않음)
		Member member = memberRepository.findByEmail(request.email())
			.filter(m -> passwordEncoder.matches(request.password(), m.getPassword()))
			.orElseThrow(() -> new BusinessException(ErrorCode.INVALID_CREDENTIALS));

		return tokens(member, sessions.create(member.getId()));
	}

	/** Redis를 기다리는 동안 DB 커넥션을 잡지 않도록 트랜잭션 없이 실행한다. 회원은 다시 읽으므로 바뀐 권한이 반영된다. */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public TokenResponse refresh(String refreshToken) {
		IssuedSession session = sessions.rotate(refreshToken);
		Member member = memberRepository.findById(session.memberId())
			.orElseThrow(() -> new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN));
		return tokens(member, session);
	}

	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void logout(String refreshToken) {
		sessions.logout(refreshToken);
	}

	public MemberResponse findMember(Long memberId) {
		return memberRepository.findById(memberId)
			.map(MemberResponse::from)
			.orElseThrow(() -> new BusinessException(ErrorCode.INVALID_CREDENTIALS));
	}

	private TokenResponse tokens(Member member, IssuedSession session) {
		return new TokenResponse(issueToken(member, session.sessionId()), "Bearer",
				jwtProperties.expiry().toSeconds(), session.refreshToken(), jwtProperties.refreshExpiry().toSeconds());
	}

	private String issueToken(Member member, String sessionId) {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
			.issuer(jwtProperties.issuer())
			.issuedAt(now)
			.expiresAt(now.plus(jwtProperties.expiry()))
			.subject(String.valueOf(member.getId())) // sub = 회원 id → @CurrentMemberId 로 꺼낸다
			.claim(SESSION_CLAIM, sessionId)
			.claim("email", member.getEmail())
			.claim(JwtConfig.ROLES_CLAIM, List.of(member.getRole().name()))
			.build();
		JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
		return jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
	}

}
