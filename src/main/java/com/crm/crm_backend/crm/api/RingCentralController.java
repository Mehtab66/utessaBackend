package com.crm.crm_backend.crm.api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.crm.application.ConnectReturnPage;
import com.crm.crm_backend.crm.api.dto.RingCentralDtos.AuthorizeResponse;
import com.crm.crm_backend.crm.api.dto.RingCentralDtos.RcCallResponse;
import com.crm.crm_backend.crm.api.dto.RingCentralDtos.RcStatus;
import com.crm.crm_backend.crm.api.dto.RingCentralDtos.SyncResult;
import com.crm.crm_backend.crm.api.dto.RingCentralDtos.WebPhoneResponse;
import com.crm.crm_backend.crm.application.RingCentralConfig;
import com.crm.crm_backend.crm.application.RingCentralService;
import com.crm.crm_backend.crm.application.RingCentralService.CallbackResult;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** RingCentral phone system: connect, browser phone credentials, call log and sync. */
@RestController
@RequestMapping("/api/v1/crm/ringcentral")
public class RingCentralController {

	private final RingCentralService service;
	private final RingCentralConfig config;
	private final ConnectReturnPage returnPage;

	public RingCentralController(RingCentralService service, RingCentralConfig config, ConnectReturnPage returnPage) {
		this.service = service;
		this.config = config;
		this.returnPage = returnPage;
	}

	@GetMapping("/status")
	public RcStatus status(@AuthenticationPrincipal UserPrincipal principal) {
		return service.status(principal);
	}

	@GetMapping("/oauth/url")
	public AuthorizeResponse authorizeUrl(@AuthenticationPrincipal UserPrincipal principal) {
		return service.authorizeUrl(principal);
	}

	/**
	 * RingCentral redirects the sign-in popup here. Public (no Utessa session): the signed
	 * {@code state} carries the practice and user. Replies with a tiny page that notifies the
	 * Utessa window and closes itself.
	 */
	@GetMapping(value = "/oauth/callback", produces = MediaType.TEXT_HTML_VALUE)
	public ResponseEntity<String> callback(
			@RequestParam(required = false) String code,
			@RequestParam(required = false) String state,
			@RequestParam(required = false) String error,
			@RequestParam(name = "error_description", required = false) String errorDescription
	) throws Exception {
		CallbackResult result = service.handleCallback(code, state, error, errorDescription);
		return returnPage.show("RingCentral", "utessa-ringcentral", result.ok(), result.message(), state, config.frontendUrl());
	}

	@PostMapping("/disconnect")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void disconnect(@AuthenticationPrincipal UserPrincipal principal) {
		service.disconnect(principal);
	}

	@PostMapping("/webphone")
	public WebPhoneResponse webPhone(@AuthenticationPrincipal UserPrincipal principal) {
		return service.webPhone(principal);
	}

	@GetMapping("/calls")
	public List<RcCallResponse> calls(
			@AuthenticationPrincipal UserPrincipal principal,
			@RequestParam(defaultValue = "50") int limit,
			@RequestParam(defaultValue = "false") boolean missed
	) {
		return service.callLog(principal, limit, missed);
	}

	@PostMapping("/sync")
	public SyncResult sync(@AuthenticationPrincipal UserPrincipal principal) {
		return service.syncMine(principal);
	}
}
