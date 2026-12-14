package com.crm.crm_backend.calendar.api;

import java.util.Map;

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
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.ZoomStatus;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.calendar.application.ZoomService;
import com.crm.crm_backend.calendar.application.ZoomWebhookService;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Each person's own Zoom connection (video links for meetings in their Google or Outlook calendar). */
@RestController
@RequestMapping("/api/v1/calendar/zoom")
public class ZoomController {

	private final ZoomService zoom;
	private final ZoomWebhookService webhook;
	private final GoogleConfig config;
	private final ObjectMapper json = new ObjectMapper();

	public ZoomController(ZoomService zoom, ZoomWebhookService webhook, GoogleConfig config) {
		this.zoom = zoom;
		this.webhook = webhook;
		this.config = config;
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
		String payload = json.writeValueAsString(Map.of("type", "utessa-zoom", "ok", result.ok(), "message", result.message()));
		String origin = json.writeValueAsString(config.frontendUrl());
		String page = """
				<!doctype html><html><head><meta charset="utf-8"><title>Zoom</title>
				<meta name="viewport" content="width=device-width,initial-scale=1"></head>
				<body style="font-family:system-ui,sans-serif;padding:32px;color:#1B1F4B">
				<h1 style="font-size:18px">%s</h1><p style="color:#555">You can close this window.</p>
				<script>
				(function(){var p=%s;try{if(window.opener&&!window.opener.closed){window.opener.postMessage(p,%s);}}catch(e){}
				setTimeout(function(){window.close();},%d);})();
				</script></body></html>
				""".formatted(HtmlUtils.htmlEscape(result.message()), payload, origin, result.ok() ? 600 : 6000);
		return ResponseEntity.ok()
				.header("Cache-Control", "no-store")
				.header("Referrer-Policy", "no-referrer")
				.header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'")
				.body(page);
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
