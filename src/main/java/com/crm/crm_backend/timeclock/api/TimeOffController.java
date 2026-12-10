package com.crm.crm_backend.timeclock.api;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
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

import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.AssignRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.BlackoutRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.BlackoutView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.CalendarView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.HolidayRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.HolidayView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.HolidaysView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PersonPolicy;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PoliciesView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PolicyRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PolicyView;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.PresetRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.RulesRequest;
import com.crm.crm_backend.timeclock.api.dto.TimeOffDtos.RulesView;
import com.crm.crm_backend.timeclock.application.HolidayService;
import com.crm.crm_backend.timeclock.application.PolicyService;
import com.crm.crm_backend.timeclock.application.TimeOffService;

/** Time off policies, company holidays, blackout dates, time off rules and the team calendar. */
@RestController
@RequestMapping("/api/v1/timeclock/time-off")
public class TimeOffController {

	private final PolicyService policies;
	private final HolidayService holidays;
	private final TimeOffService timeOff;

	public TimeOffController(PolicyService policies, HolidayService holidays, TimeOffService timeOff) {
		this.policies = policies;
		this.holidays = holidays;
		this.timeOff = timeOff;
	}

	/* ── Policies ───────────────────────────────────────────────────── */

	@GetMapping("/policies")
	public PoliciesView policies(@AuthenticationPrincipal UserPrincipal p) {
		return policies.list(p);
	}

	@PostMapping("/policies")
	@ResponseStatus(HttpStatus.CREATED)
	public PolicyView createPolicy(@AuthenticationPrincipal UserPrincipal p, @RequestBody PolicyRequest body) {
		return policies.create(p, body);
	}

	@PutMapping("/policies/{id}")
	public PolicyView updatePolicy(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody PolicyRequest body) {
		return policies.update(p, id, body);
	}

	@DeleteMapping("/policies/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deletePolicy(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		policies.delete(p, id);
	}

	@PostMapping("/policies/assign")
	public PersonPolicy assign(@AuthenticationPrincipal UserPrincipal p, @RequestBody AssignRequest body) {
		return policies.assign(p, body);
	}

	/* ── Holidays ───────────────────────────────────────────────────── */

	@GetMapping("/holidays")
	public HolidaysView holidays(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) Integer year) {
		return holidays.list(p, year);
	}

	@PostMapping("/holidays")
	@ResponseStatus(HttpStatus.CREATED)
	public HolidayView createHoliday(@AuthenticationPrincipal UserPrincipal p, @RequestBody HolidayRequest body) {
		return holidays.create(p, body);
	}

	@PostMapping("/holidays/presets")
	public Map<String, Integer> addPresets(@AuthenticationPrincipal UserPrincipal p, @RequestBody PresetRequest body) {
		return Map.of("added", holidays.addPresets(p, body));
	}

	@PutMapping("/holidays/{id}")
	public HolidayView updateHoliday(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody HolidayRequest body) {
		return holidays.update(p, id, body);
	}

	@DeleteMapping("/holidays/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteHoliday(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		holidays.delete(p, id);
	}

	/* ── Rules and blackout dates ───────────────────────────────────── */

	@GetMapping("/rules")
	public RulesView rules(@AuthenticationPrincipal UserPrincipal p) {
		return timeOff.rules(p);
	}

	@PutMapping("/rules")
	public RulesView updateRules(@AuthenticationPrincipal UserPrincipal p, @RequestBody RulesRequest body) {
		return timeOff.updateRules(p, body);
	}

	@PostMapping("/blackouts")
	@ResponseStatus(HttpStatus.CREATED)
	public BlackoutView createBlackout(@AuthenticationPrincipal UserPrincipal p, @RequestBody BlackoutRequest body) {
		return timeOff.createBlackout(p, body);
	}

	@PutMapping("/blackouts/{id}")
	public BlackoutView updateBlackout(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody BlackoutRequest body) {
		return timeOff.updateBlackout(p, id, body);
	}

	@DeleteMapping("/blackouts/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteBlackout(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		timeOff.deleteBlackout(p, id);
	}

	/* ── Calendar ───────────────────────────────────────────────────── */

	@GetMapping("/calendar")
	public CalendarView calendar(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return timeOff.calendar(p, from, to);
	}
}
