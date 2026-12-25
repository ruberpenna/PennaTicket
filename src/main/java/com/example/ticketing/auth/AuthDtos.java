package com.example.ticketing.auth;

import com.example.ticketing.member.Member;
import com.example.ticketing.member.MemberRole;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AuthDtos {

	private AuthDtos() {
	}

	public record SignupRequest(
			@NotBlank @Email @Size(max = 100) String email,
			@NotBlank @Size(min = 8, max = 64) String password,
			@NotBlank @Size(max = 50) String name) {
	}

	public record LoginRequest(@NotBlank String email, @NotBlank String password) {
	}

	/** 재발급과 로그아웃 요청 */
	public record RefreshTokenRequest(@NotBlank @Size(max = 200) String refreshToken) {
	}

	/** @param expiresIn 액세스 토큰이 만료될 때까지 남은 초 */
	public record TokenResponse(String accessToken, String tokenType, long expiresIn, String refreshToken,
			long refreshExpiresIn) {
	}

	public record MemberResponse(Long id, String email, String name, MemberRole role) {

		static MemberResponse from(Member m) {
			return new MemberResponse(m.getId(), m.getEmail(), m.getName(), m.getRole());
		}

	}

}
