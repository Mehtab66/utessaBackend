package com.crm.crm_backend.identity.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.identity.api.dto.AuthResponse;
import com.crm.crm_backend.identity.api.dto.LoginRequest;
import com.crm.crm_backend.identity.api.dto.MeResponse;
import com.crm.crm_backend.identity.api.dto.ResendCodeRequest;
import com.crm.crm_backend.identity.api.dto.SignupRequest;
import com.crm.crm_backend.identity.api.dto.SignupResponse;
import com.crm.crm_backend.identity.api.dto.VerifyEmailRequest;
import com.crm.crm_backend.identity.application.AuthService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

	private final AuthService authService;
	private final SessionCookieService sessionCookieService;
	private final com.crm.crm_backend.identity.application.PasswordResetService passwordReset;

	public AuthController(AuthService authService, SessionCookieService sessionCookieService,
			com.crm.crm_backend.identity.application.PasswordResetService passwordReset) {
		this.authService = authService;
		this.sessionCookieService = sessionCookieService;
		this.passwordReset = passwordReset;
	}

	public record ForgotPasswordRequest(String email) {
	}

	public record ResetTokenRequest(String token) {
	}

	public record ResetPasswordRequest(String token, String password) {
	}

	/** Always answers the same way, whether or not the email has an account. */
	@PostMapping("/forgot-password")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void forgotPassword(@RequestBody ForgotPasswordRequest request) {
		passwordReset.request(request == null ? null : request.email());
	}

	@PostMapping("/reset-password/check")
	public com.crm.crm_backend.identity.application.PasswordResetService.ResetPreview checkReset(@RequestBody ResetTokenRequest request) {
		return passwordReset.preview(request == null ? null : request.token());
	}

	@PostMapping("/reset-password")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public ResponseEntity<Void> resetPassword(@RequestBody ResetPasswordRequest request) {
		passwordReset.reset(request == null ? null : request.token(), request == null ? null : request.password());
		// Sign this browser out too; the person signs in with the new password
		return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, sessionCookieService.clear().toString()).build();
	}

	@PostMapping("/signup")
	@ResponseStatus(HttpStatus.CREATED)
	public SignupResponse signup(@Valid @RequestBody SignupRequest request) {
		return authService.signup(request);
	}

	@PostMapping("/verify-email")
	public ResponseEntity<AuthResponse> verifyEmail(@Valid @RequestBody VerifyEmailRequest request) {
		return withSession(authService.verifyEmail(request));
	}

	@PostMapping("/resend-code")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void resendCode(@Valid @RequestBody ResendCodeRequest request) {
		authService.resendCode(request);
	}

	@PostMapping("/login")
	public ResponseEntity<AuthResponse> login(@Valid @RequestBody LoginRequest request) {
		return withSession(authService.login(request));
	}

	@PostMapping("/logout")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public ResponseEntity<Void> logout() {
		return ResponseEntity.noContent()
				.header(HttpHeaders.SET_COOKIE, sessionCookieService.clear().toString())
				.build();
	}

	@GetMapping("/me")
	public MeResponse me(@AuthenticationPrincipal UserPrincipal principal) {
		return authService.me(principal);
	}

	private ResponseEntity<AuthResponse> withSession(AuthResponse auth) {
		// Keep token out of browser JS; session lives in HttpOnly cookie.
		AuthResponse body = new AuthResponse(null, auth.user());
		return ResponseEntity.ok()
				.header(HttpHeaders.SET_COOKIE, sessionCookieService.create(auth.token()).toString())
				.body(body);
	}
}
