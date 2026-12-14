package com.crm.crm_backend.identity.api;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.identity.application.AccountService;
import com.crm.crm_backend.identity.application.AccountService.Account;
import com.crm.crm_backend.identity.application.AccountService.AccountUpdate;
import com.crm.crm_backend.identity.application.AccountService.Security;
import com.crm.crm_backend.identity.application.AuthService;
import com.crm.crm_backend.identity.application.SessionService;
import com.crm.crm_backend.identity.application.TwoStepService;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** My profile: the signed-in person's own login account, password, sessions, photo and bell settings. */
@RestController
@RequestMapping("/api/v1/me/account")
public class AccountController {

	private final AccountService accounts;
	private final AuthService auth;
	private final SessionCookieService cookies;
	private final TwoStepService twoStep;

	public AccountController(AccountService accounts, AuthService auth, SessionCookieService cookies, TwoStepService twoStep) {
		this.twoStep = twoStep;
		this.accounts = accounts;
		this.auth = auth;
		this.cookies = cookies;
	}

	public record PasswordChange(String currentPassword, String newPassword) {
	}

	public record Ended(int ended) {
	}

	public record CodeBody(String code) {
	}

	public record PasswordBody(String password) {
	}

	/* ── Two-step sign-in ──────────────────────────────────────────── */

	@PostMapping("/two-step/setup")
	public TwoStepService.Setup twoStepSetup(@AuthenticationPrincipal UserPrincipal p) {
		return twoStep.setup(p);
	}

	@PostMapping("/two-step/enable")
	public TwoStepService.BackupCodes twoStepEnable(@AuthenticationPrincipal UserPrincipal p, @RequestBody CodeBody body) {
		return twoStep.enable(p, body == null ? null : body.code());
	}

	@PostMapping("/two-step/disable")
	public Account twoStepDisable(@AuthenticationPrincipal UserPrincipal p, @RequestBody PasswordBody body) {
		twoStep.disable(p, body == null ? null : body.password());
		return accounts.account(p);
	}

	@PostMapping("/two-step/backup-codes")
	public TwoStepService.BackupCodes twoStepBackupCodes(@AuthenticationPrincipal UserPrincipal p, @RequestBody PasswordBody body) {
		return twoStep.regenerate(p, body == null ? null : body.password());
	}

	@GetMapping
	public Account get(@AuthenticationPrincipal UserPrincipal p) {
		return accounts.account(p);
	}

	@PutMapping
	public Account update(@AuthenticationPrincipal UserPrincipal p, @RequestBody AccountUpdate body) {
		return accounts.update(p, body == null ? new AccountUpdate(null, null, null) : body);
	}

	/** Signs out every other device and gives this browser a fresh session. */
	@PostMapping("/password")
	public ResponseEntity<Void> changePassword(@AuthenticationPrincipal UserPrincipal p, @RequestBody PasswordChange body) {
		User user = accounts.changePassword(p, body == null ? null : body.currentPassword(), body == null ? null : body.newPassword());
		String token = auth.sessionFor(user).token();
		return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookies.create(token).toString()).build();
	}

	@GetMapping("/security")
	public Security security(@AuthenticationPrincipal UserPrincipal p, HttpServletRequest request) {
		return accounts.security(p, current(request));
	}

	@DeleteMapping("/sessions/{id}")
	public ResponseEntity<Void> endSession(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, HttpServletRequest request) {
		accounts.endSession(p, id);
		// Ending this browser's own session is the same as signing out
		if (id.equals(current(request))) {
			return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookies.clear().toString()).build();
		}
		return ResponseEntity.noContent().build();
	}

	@PostMapping("/sessions/sign-out-others")
	public Ended endOthers(@AuthenticationPrincipal UserPrincipal p, HttpServletRequest request) {
		UUID current = current(request);
		if (current == null) {
			// An older login without a session id: signing out "others" would also end nothing we can keep
			throw ApiException.badRequest("Sign out and sign in again first, then try this.");
		}
		return new Ended(accounts.endOtherSessions(p, current));
	}

	@GetMapping("/photo")
	public ResponseEntity<byte[]> photo(@AuthenticationPrincipal UserPrincipal p) {
		AccountService.Photo photo = accounts.photo(p);
		return ResponseEntity.ok()
				.contentType(MediaType.parseMediaType(photo.contentType()))
				.cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate())
				.header("X-Content-Type-Options", "nosniff")
				.body(photo.content());
	}

	@PostMapping(value = "/photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public Account savePhoto(@AuthenticationPrincipal UserPrincipal p, @RequestParam("file") MultipartFile file) throws IOException {
		if (file == null || file.isEmpty()) {
			throw ApiException.badRequest("Choose a photo.");
		}
		return accounts.savePhoto(p, file.getBytes());
	}

	@DeleteMapping("/photo")
	public Account removePhoto(@AuthenticationPrincipal UserPrincipal p) {
		return accounts.removePhoto(p);
	}

	@PutMapping("/bell")
	@ResponseStatus(HttpStatus.OK)
	public Account saveBell(@AuthenticationPrincipal UserPrincipal p, @RequestBody Map<String, Boolean> body) {
		return accounts.saveBell(p, body);
	}

	private static UUID current(HttpServletRequest request) {
		return request.getAttribute(SessionService.REQUEST_ATTR) instanceof UUID id ? id : null;
	}
}
