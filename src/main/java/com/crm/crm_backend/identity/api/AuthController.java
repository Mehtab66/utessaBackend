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
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

	private final AuthService authService;
	private final SessionCookieService sessionCookieService;
	private final com.crm.crm_backend.identity.application.PasswordResetService passwordReset;
	private final com.crm.crm_backend.identity.application.SessionService sessions;
	private final com.crm.crm_backend.shared.security.JwtService jwtService;

	public AuthController(AuthService authService, SessionCookieService sessionCookieService,
			com.crm.crm_backend.identity.application.PasswordResetService passwordReset,
			com.crm.crm_backend.identity.application.SessionService sessions,
			com.crm.crm_backend.shared.security.JwtService jwtService) {
		this.sessions = sessions;
		this.jwtService = jwtService;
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

	/** Answer when the password is right and a two-step code is still needed (no session yet). */
	public record TwoStepRequired(boolean twoStepRequired, String ticket) {
	}

	public record TwoStepLogin(String ticket, String code, Boolean rememberMe) {
		boolean remember() {
			return Boolean.TRUE.equals(rememberMe);
		}
	}

	@PostMapping("/login")
	public ResponseEntity<?> login(@Valid @RequestBody LoginRequest request) {
		AuthService.LoginResult r = authService.login(request);
		if (r.twoStepTicket() != null) {
			return ResponseEntity.ok(new TwoStepRequired(true, r.twoStepTicket()));
		}
		return withSession(r.auth(), request.remember());
	}

	@PostMapping("/login/two-step")
	public ResponseEntity<AuthResponse> loginTwoStep(@RequestBody TwoStepLogin request) {
		return withSession(
				authService.completeTwoStep(request == null ? null : request.ticket(), request == null ? null : request.code()),
				request != null && request.remember());
	}

	@PostMapping("/logout")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public ResponseEntity<Void> logout(jakarta.servlet.http.HttpServletRequest request) {
		endSession(request);
		return ResponseEntity.noContent()
				.header(HttpHeaders.SET_COOKIE, sessionCookieService.clear().toString())
				.build();
	}

	@GetMapping("/me")
	public MeResponse me(@AuthenticationPrincipal UserPrincipal principal) {
		if (principal == null) {
			throw ApiException.unauthorized("Sign in to continue.");
		}
		return authService.me(principal);
	}

	/** Ends this browser's sign-in session, so it leaves the "Where you're signed in" list. */
	private void endSession(jakarta.servlet.http.HttpServletRequest request) {
		if (request.getCookies() == null) {
			return;
		}
		for (jakarta.servlet.http.Cookie c : request.getCookies()) {
			if (!SessionCookieService.COOKIE_NAME.equals(c.getName())) {
				continue;
			}
			try {
				UserPrincipal p = jwtService.parse(c.getValue());
				java.util.UUID sid = jwtService.sessionId(c.getValue());
				if (sid != null) {
					sessions.end(p.userId(), sid, "SIGNED_OUT");
				}
			} catch (Exception ignored) {
				// An expired or broken cookie: nothing to end
			}
		}
	}

	private ResponseEntity<AuthResponse> withSession(AuthResponse auth) {
		return withSession(auth, true);
	}

	private ResponseEntity<AuthResponse> withSession(AuthResponse auth, boolean rememberMe) {
		// Keep token out of browser JS; session lives in HttpOnly cookie.
		AuthResponse body = new AuthResponse(null, auth.user());
		return ResponseEntity.ok()
				.header(HttpHeaders.SET_COOKIE, sessionCookieService.create(auth.token(), rememberMe).toString())
				.body(body);
	}
}
