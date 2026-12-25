package com.example.ticketing.auth;

import java.net.URI;

import com.example.ticketing.auth.AuthDtos.LoginRequest;
import com.example.ticketing.auth.AuthDtos.MemberResponse;
import com.example.ticketing.auth.AuthDtos.RefreshTokenRequest;
import com.example.ticketing.auth.AuthDtos.SignupRequest;
import com.example.ticketing.auth.AuthDtos.TokenResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "회원/인증")
@RestController
public class AuthController {

	private final AuthService authService;

	public AuthController(AuthService authService) {
		this.authService = authService;
	}

	@Operation(summary = "회원가입")
	@PostMapping("/api/auth/signup")
	ResponseEntity<MemberResponse> signup(@Valid @RequestBody SignupRequest request) {
		MemberResponse member = authService.signup(request);
		return ResponseEntity.created(URI.create("/api/members/me")).body(member);
	}

	@Operation(summary = "로그인", description = "액세스 토큰(JWT)과 리프레시 토큰을 발급한다. 이후 요청에 Authorization: Bearer {액세스 토큰}")
	@PostMapping("/api/auth/login")
	TokenResponse login(@Valid @RequestBody LoginRequest request) {
		return authService.login(request);
	}

	@Operation(summary = "토큰 재발급",
			description = "두 토큰을 모두 새로 발급한다. 보낸 리프레시 토큰은 더 이상 쓸 수 없고, 다시 보내면 로그인이 끊긴다.")
	@PostMapping("/api/auth/refresh")
	TokenResponse refresh(@Valid @RequestBody RefreshTokenRequest request) {
		return authService.refresh(request.refreshToken());
	}

	@Operation(summary = "로그아웃", description = "이 로그인에서 발급된 리프레시 토큰과 액세스 토큰을 모두 못 쓰게 한다.")
	@PostMapping("/api/auth/logout")
	ResponseEntity<Void> logout(@Valid @RequestBody RefreshTokenRequest request) {
		authService.logout(request.refreshToken());
		return ResponseEntity.noContent().build();
	}

	@Operation(summary = "내 정보")
	@SecurityRequirement(name = "bearerAuth")
	@GetMapping("/api/members/me")
	MemberResponse me(@CurrentMemberId Long memberId) {
		return authService.findMember(memberId);
	}

}
