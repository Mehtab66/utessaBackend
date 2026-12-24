package com.crm.crm_backend.calendar.api;

import java.util.List;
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

import com.crm.crm_backend.crm.application.ConnectReturnPage;
import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarResponse;
import com.crm.crm_backend.calendar.api.CalendarDtos.MicrosoftStatus;
import com.crm.crm_backend.calendar.api.CalendarDtos.ShowCalendarRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.SyncSummary;
import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.calendar.application.MicrosoftCalendarService;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

/** Each person's own Microsoft 365 / Outlook calendar connection (phase 8). Events are read through /calendar/events. */
@RestController
@RequestMapping("/api/v1/calendar/microsoft")
public class MicrosoftCalendarController {

	private final MicrosoftCalendarService microsoft;
	private final GoogleConfig config;
	private final ConnectReturnPage returnPage;

	public MicrosoftCalendarController(MicrosoftCalendarService microsoft, GoogleConfig config, ConnectReturnPage returnPage) {
		this.microsoft = microsoft;
		this.config = config;
		this.returnPage = returnPage;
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
		return returnPage.show("Outlook Calendar", "utessa-microsoft", result.ok(), result.message(), state, config.frontendUrl());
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
