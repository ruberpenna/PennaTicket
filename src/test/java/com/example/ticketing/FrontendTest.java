package com.example.ticketing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FrontendTest {

	@Autowired
	MockMvcTester mvc;

	@Test
	void 예매_화면과_정적_파일은_공개한다() {
		assertThat(mvc.get().uri("/")).hasStatusOk();
		for (String path : new String[] { "/index.html", "/ui/app.js", "/ui/app.css", "/ui/stage.svg" }) {
			assertThat(mvc.get().uri(path)).hasStatusOk();
		}
	}

	@Test
	void 개인_화면의_데이터는_계속_인증이_필요하다() {
		for (String path : new String[] { "/api/reservations/me", "/api/notifications/me", "/api/members/me" }) {
			assertThat(mvc.get().uri(path)).hasStatus(HttpStatus.UNAUTHORIZED);
		}
	}
}
