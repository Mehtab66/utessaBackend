package com.crm.crm_backend.timeclock.api;

import java.util.UUID;

import org.springframework.http.HttpStatus;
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

import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.AttendanceRulesRequest;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.AttendanceRulesView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.EventView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.ExcuseRequest;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.ManualRequest;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.NoticeView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.PersonView;
import com.crm.crm_backend.timeclock.api.dto.AttendanceDtos.TeamView;
import com.crm.crm_backend.timeclock.application.AttendanceService;

/** Attendance points: a person's record, the team, excusing points and the rules. */
@RestController
@RequestMapping("/api/v1/timeclock/attendance")
public class AttendanceController {

	private final AttendanceService attendance;

	public AttendanceController(AttendanceService attendance) {
		this.attendance = attendance;
	}

	@GetMapping
	public PersonView person(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) UUID userId) {
		return attendance.person(p, userId);
	}

	@GetMapping("/team")
	public TeamView team(@AuthenticationPrincipal UserPrincipal p) {
		return attendance.team(p);
	}

	@PostMapping("/events")
	@ResponseStatus(HttpStatus.CREATED)
	public EventView add(@AuthenticationPrincipal UserPrincipal p, @RequestBody ManualRequest body) {
		return attendance.addManual(p, body);
	}

	@PostMapping("/events/{id}/excuse")
	public EventView excuse(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) ExcuseRequest body) {
		return attendance.excuse(p, id, body);
	}

	@PostMapping("/notices/{id}/acknowledge")
	public NoticeView acknowledge(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return attendance.acknowledge(p, id);
	}

	@GetMapping("/rules")
	public AttendanceRulesView rules(@AuthenticationPrincipal UserPrincipal p) {
		return attendance.rules(p);
	}

	@PutMapping("/rules")
	public AttendanceRulesView saveRules(@AuthenticationPrincipal UserPrincipal p, @RequestBody AttendanceRulesRequest body) {
		return attendance.saveRules(p, body);
	}
}
