package com.crm.crm_backend.team.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.identity.api.dto.AuthResponse;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.crm.crm_backend.team.api.TeamDtos.AcceptRequest;
import com.crm.crm_backend.team.api.TeamDtos.InvitePreview;
import com.crm.crm_backend.team.application.TeamService;

import jakarta.validation.Valid;

/** Public invite link endpoints: the link token is the only credential. */
@RestController
@RequestMapping("/api/v1/invites")
public class InviteController {

	private final TeamService service;
	private final SessionCookieService cookies;

	public InviteController(TeamService service, SessionCookieService cookies) {
		this.service = service;
		this.cookies = cookies;
	}

	@GetMapping("/{token}")
	public InvitePreview preview(@PathVariable String token) {
		return service.preview(token);
	}

	@PostMapping("/{token}/accept")
	public ResponseEntity<AuthResponse> accept(@PathVariable String token, @Valid @RequestBody AcceptRequest r) {
		AuthResponse auth = service.accept(token, r);
		// Same as login: the token lives only in the HttpOnly cookie.
		return ResponseEntity.ok()
				.header(HttpHeaders.SET_COOKIE, cookies.create(auth.token()).toString())
				.body(new AuthResponse(null, auth.user()));
	}
}
