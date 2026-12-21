package com.crm.crm_backend.calendar.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.MicrosoftStatus;
import com.crm.crm_backend.calendar.api.CalendarDtos.ShowCalendarRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.SyncSummary;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.calendar.application.MicrosoftCalendarService;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Valid;

/** Each person's own Microsoft 365 / Outlook calendar connection (phase 8). Events are read through /calendar/events. */
@RestController
@RequestMapping("/api/v1/calendar/microsoft")
public class MicrosoftCalendarController {

	private final MicrosoftCalendarService microsoft;
	private final GoogleConfig config;
	private final ObjectMapper json = new ObjectMapper();

	public MicrosoftCalendarController(MicrosoftCalendarService microsoft, GoogleConfig config) {
		this.microsoft = microsoft;
		this.config = config;
	}

	@GetMapping("/status")
	public MicrosoftStatus status(@AuthenticationPrincipal UserPrincipal p) {
		return microsoft.status(p);
	}

	@GetMapping("/oauth/url")
	public AuthorizeResponse authorizeUrl(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(defaultValue = "false") boolean mail) {
		return microsoft.authorizeUrl(p, mail);
	}

	/** Microsoft redirects the sign-in popup here. Public: the signed state carries the practice and user. */
	@GetMapping(value = "/oauth/callback", produces = MediaType.TEXT_HTML_VALUE)
	public ResponseEntity<String> callback(@RequestParam(required = false) String code,
			@RequestParam(required = false) String state, @RequestParam(required = false) String error,
			@RequestParam(name = "error_description", required = false) String errorDescription) throws Exception {
		CallbackResult result = microsoft.handleCallback(code, state, error, errorDescription);
		String payload = json.writeValueAsString(Map.of("type", "utessa-microsoft", "ok", result.ok(), "message", result.message()));
		String origin = json.writeValueAsString(config.frontendUrl());
		String page = """
				<!doctype html><html><head><meta charset="utf-8"><title>Outlook Calendar</title>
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
		microsoft.disconnect(p);
	}

	@GetMapping("/calendars")
	public List<CalendarResponse> calendars(@AuthenticationPrincipal UserPrincipal p) {
		return microsoft.calendars(p);
	}

	@PostMapping("/calendars/refresh")
	public List<CalendarResponse> refreshCalendars(@AuthenticationPrincipal UserPrincipal p) {
		return microsoft.refreshCalendars(p);
	}

	@PutMapping("/calendars/{id}")
	public CalendarResponse showCalendar(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@Valid @RequestBody ShowCalendarRequest r) {
		return microsoft.setShown(p, id, r.shown());
	}

	@PostMapping("/sync")
	public SyncSummary syncNow(@AuthenticationPrincipal UserPrincipal p, @RequestParam(defaultValue = "0") long maxAgeSeconds) {
		return microsoft.syncNow(p, maxAgeSeconds);
	}
}
