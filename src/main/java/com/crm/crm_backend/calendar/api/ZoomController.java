package com.crm.crm_backend.calendar.api;


import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.crm.application.ConnectReturnPage;
import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.ZoomStatus;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.calendar.application.ZoomService;
import com.crm.crm_backend.calendar.application.ZoomWebhookService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Each person's own Zoom connection (video links for meetings in their Google or Outlook calendar). */
@RestController
@RequestMapping("/api/v1/calendar/zoom")
public class ZoomController {

	private final ZoomService zoom;
	private final ZoomWebhookService webhook;
	private final GoogleConfig config;
	private final ConnectReturnPage returnPage;

	public ZoomController(ZoomService zoom, ZoomWebhookService webhook, GoogleConfig config, ConnectReturnPage returnPage) {
		this.zoom = zoom;
		this.webhook = webhook;
		this.config = config;
		this.returnPage = returnPage;
	}

	@GetMapping("/status")
	public ZoomStatus status(@AuthenticationPrincipal UserPrincipal p) {
		return zoom.status(p);
	}

	@GetMapping("/oauth/url")
	public AuthorizeResponse authorizeUrl(@AuthenticationPrincipal UserPrincipal p) {
		return zoom.authorizeUrl(p);
	}

	/** Zoom redirects the sign-in popup here. Public: the signed state carries the practice and user. */
	@GetMapping(value = "/oauth/callback", produces = MediaType.TEXT_HTML_VALUE)
	public ResponseEntity<String> callback(@RequestParam(required = false) String code,
			@RequestParam(required = false) String state, @RequestParam(required = false) String error) throws Exception {
		CallbackResult result = zoom.handleCallback(code, state, error);
		return returnPage.show("Zoom", "utessa-zoom", result.ok(), result.message(), state, config.frontendUrl());
	}

	@PostMapping("/disconnect")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void disconnect(@AuthenticationPrincipal UserPrincipal p) {
		zoom.disconnect(p);
	}

	/**
	 * Zoom's event notices (app removed, endpoint check). Public: each notice is checked with Zoom's signature.
	 * The raw body is read as text so the signature is checked on exactly what Zoom sent.
	 */
	@PostMapping(value = "/webhook", consumes = MediaType.ALL_VALUE)
	public ResponseEntity<Object> webhook(@RequestBody(required = false) String body,
			@RequestHeader(name = "x-zm-signature", required = false) String signature,
			@RequestHeader(name = "x-zm-request-timestamp", required = false) String timestamp) {
		ZoomWebhookService.Reply r = webhook.handle(body, signature, timestamp);
		return r.body() == null ? ResponseEntity.status(r.status()).build() : ResponseEntity.status(r.status()).body(r.body());
	}
}
