package com.example.ticketing.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import com.example.ticketing.TestMembers;
import com.example.ticketing.auth.AuthDtos.LoginRequest;
import com.example.ticketing.auth.AuthDtos.TokenResponse;
import com.example.ticketing.common.BusinessException;
import com.example.ticketing.config.JwtProperties;
import com.example.ticketing.member.MemberRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** 토큰 재발급(회전), 재사용 감지, 로그아웃 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RefreshTokenTest {

	private static final String PASSWORD = "test-password-1234";

	private record Tokens(String access, String refresh) {
	}

	@Autowired
	MockMvcTester mvc;

	@Autowired
	LoginSessionStore sessions;

	@Autowired
	MemberRepository memberRepository;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	JwtEncoder jwtEncoder;

	@Autowired
	JwtProperties jwtProperties;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	private String email;

	@BeforeEach
	void 가입한다() {
		email = "refresh" + System.nanoTime() + "@test.local";
		assertThat(post("/api/auth/signup", """
				{ "email": "%s", "password": "%s", "name": "테스터" }
				""".formatted(email, PASSWORD))).hasStatus(HttpStatus.CREATED);
	}

	@Test
	void 재발급하면_두_토큰이_모두_바뀌고_새_토큰으로_이용할_수_있다() throws Exception {
		Tokens first = login();
		Tokens second = tokens(refresh(first.refresh()));

		assertThat(second.refresh()).isNotEqualTo(first.refresh());
		assertThat(me(second.access())).hasStatusOk();
		assertThat(refresh(second.refresh())).hasStatusOk();
	}

	@Test
	void 이미_쓴_리프레시_토큰이_다시_오면_새_토큰까지_모두_끊는다() throws Exception {
		Tokens stolen = login();
		Tokens current = tokens(refresh(stolen.refresh()));

		assertUnauthorized(refresh(stolen.refresh()));

		assertUnauthorized(refresh(current.refresh()));
		assertThat(me(current.access())).hasStatus(HttpStatus.UNAUTHORIZED);
	}

	@Test
	void 로그아웃하면_리프레시_토큰과_액세스_토큰을_모두_못_쓴다() throws Exception {
		Tokens tokens = login();
		assertThat(me(tokens.access())).hasStatusOk();

		assertThat(logout(tokens.refresh())).hasStatus(HttpStatus.NO_CONTENT);

		assertThat(me(tokens.access())).hasStatus(HttpStatus.UNAUTHORIZED);
		assertUnauthorized(refresh(tokens.refresh()));
		assertThat(logout(tokens.refresh())).as("다시 로그아웃해도 문제없다").hasStatus(HttpStatus.NO_CONTENT);
	}

	@Test
	void 만료_직후_봐주는_시간에도_끊긴_로그인의_액세스_토큰은_막힌다() throws Exception {
		JwtProperties oneSecond = new JwtProperties("", Duration.ofSeconds(1), Duration.ofMinutes(5),
				jwtProperties.issuer());
		AuthService shortLived = new AuthService(memberRepository, passwordEncoder, jwtEncoder, oneSecond,
				new LoginSessionStore(redis, oneSecond));
		LoginRequest credentials = new LoginRequest(email, PASSWORD);

		TokenResponse active = shortLived.login(credentials);
		TokenResponse loggedOut = shortLived.login(credentials);
		shortLived.logout(loggedOut.refreshToken());
		TokenResponse stolen = shortLived.login(credentials);
		TokenResponse reissued = shortLived.refresh(stolen.refreshToken());
		assertThatThrownBy(() -> shortLived.refresh(stolen.refreshToken())).as("재사용 감지")
			.isInstanceOf(BusinessException.class);

		Thread.sleep(2_000); // 세 토큰 모두 만료 시각이 지났다

		assertThat(me(active.accessToken())).as("JWT 검증은 시계 오차를 감안해 만료 후 60초까지 받아 준다").hasStatusOk();
		assertThat(me(loggedOut.accessToken())).as("로그아웃").hasStatus(HttpStatus.UNAUTHORIZED);
		assertThat(me(reissued.accessToken())).as("재사용 감지로 끊김").hasStatus(HttpStatus.UNAUTHORIZED);
	}

	@Test
	void 재발급_도중_DB가_실패하면_같은_토큰으로_다시_시도할_수_있다() throws Exception {
		MemberRepository brokenDb = mock(MemberRepository.class, call -> {
			throw new DataAccessResourceFailureException("DB 연결 끊김");
		});
		AuthService duringOutage = new AuthService(brokenDb, passwordEncoder, jwtEncoder, jwtProperties, sessions);
		String token = login().refresh();

		assertThatThrownBy(() -> duringOutage.refresh(token)).isInstanceOf(DataAccessResourceFailureException.class);

		assertThat(refresh(token)).as("토큰을 이미 쓴 것으로 보지 않는다").hasStatusOk();
	}

	@Test
	void 액세스_토큰에서_알아낸_세션_id로는_남의_로그인을_끊을_수_없다() throws Exception {
		Tokens victim = login();

		assertUnauthorized(refresh(sessionId(victim.access()) + ".guess"));

		assertThat(me(victim.access())).hasStatusOk();
		assertThat(refresh(victim.refresh())).hasStatusOk();
	}

	@Test
	void 한_기기에서_로그아웃해도_다른_기기는_그대로다() throws Exception {
		Tokens phone = login();
		Tokens pc = login();

		logout(phone.refresh());

		assertThat(me(pc.access())).hasStatusOk();
		assertThat(refresh(pc.refresh())).hasStatusOk();
	}

	@Test
	void 같은_리프레시_토큰으로_동시에_요청해도_하나만_성공한다() throws Exception {
		String token = sessions.create(TestMembers.create(memberRepository)).refreshToken();
		Callable<Boolean> attempt = () -> {
			try {
				sessions.rotate(token);
				return true;
			}
			catch (BusinessException e) {
				return false;
			}
		};

		int succeeded = 0;
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Boolean>> results = executor.invokeAll(Stream.generate(() -> attempt).limit(20).toList());
			for (Future<Boolean> result : results) {
				succeeded += result.get() ? 1 : 0;
			}
		}
		assertThat(succeeded).isEqualTo(1);
	}

	@Test
	void 재발급하면_바뀐_권한이_반영된다() throws Exception {
		Tokens user = login();
		jdbc.update("update member set role = 'ADMIN' where email = ?", email);

		assertThat(me(tokens(refresh(user.refresh())).access())).hasStatusOk()
			.bodyJson()
			.extractingPath("$.role")
			.isEqualTo("ADMIN");
	}

	@Test
	void 토큰_원문은_Redis에_없고_만료_시간이_걸려_있다() throws Exception {
		Tokens tokens = login();
		String key = "auth:session:" + sessionId(tokens.access());

		String stored = key + redis.opsForHash().entries(key);
		assertThat(stored).contains("memberId", "tokenHash");
		assertThat(tokens.refresh().split("\\.")).hasSize(2).noneMatch(stored::contains);
		assertThat(redis.getExpire(key)).isBetween(1L, 300L);
	}

	@Test
	void 형식이_틀리거나_없는_토큰이면_401() {
		for (String bad : List.of("abc", ".abc", "abc.", "none.none")) {
			assertUnauthorized(refresh(bad));
		}
		assertThat(refresh("")).hasStatus(HttpStatus.BAD_REQUEST);
	}

	private static void assertUnauthorized(MvcTestResult result) {
		assertThat(result).hasStatus(HttpStatus.UNAUTHORIZED)
			.bodyJson()
			.extractingPath("$.title")
			.isEqualTo("INVALID_REFRESH_TOKEN");
	}

	/** JWT의 내용은 서명만 됐을 뿐 암호화된 게 아니라서 누구나 읽을 수 있다. */
	private static String sessionId(String accessToken) {
		String claims = new String(Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]), StandardCharsets.UTF_8);
		return JsonPath.read(claims, "$.sid");
	}

	private Tokens login() throws Exception {
		return tokens(post("/api/auth/login", """
				{ "email": "%s", "password": "%s" }
				""".formatted(email, PASSWORD)));
	}

	private static Tokens tokens(MvcTestResult result) throws Exception {
		assertThat(result).hasStatusOk();
		String body = result.getResponse().getContentAsString();
		return new Tokens(JsonPath.read(body, "$.accessToken"), JsonPath.read(body, "$.refreshToken"));
	}

	private MvcTestResult refresh(String token) {
		return post("/api/auth/refresh", "{ \"refreshToken\": \"%s\" }".formatted(token));
	}

	private MvcTestResult logout(String token) {
		return post("/api/auth/logout", "{ \"refreshToken\": \"%s\" }".formatted(token));
	}

	private MvcTestResult me(String accessToken) {
		return mvc.get()
			.uri("/api/members/me")
			.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
			.exchange();
	}

	private MvcTestResult post(String uri, String json) {
		return mvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(json).exchange();
	}

}
