package com.crm.crm_backend.timeclock.api;

import java.time.LocalDate;
import java.util.List;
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
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AssignRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AutoFillRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AutoFillResult;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AvailabilityRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.AvailabilityView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.CandidatesView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.DecideTradeRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.GiveAwayRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.OpenShiftRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.OpenShiftView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PatternRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PatternView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PatternsView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PublishRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.PublishResult;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.ScheduleRulesRequest;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.ScheduleRulesView;
import com.crm.crm_backend.timeclock.api.dto.ScheduleDtos.TradeView;
import com.crm.crm_backend.timeclock.application.AutoScheduleService;
import com.crm.crm_backend.timeclock.application.OpenShiftService;

/** The self-running schedule: patterns, availability, publishing, open shifts and shift trades. */
@RestController
@RequestMapping("/api/v1/timeclock/schedule")
public class ScheduleController {

	private final AutoScheduleService auto;
	private final OpenShiftService open;

	public ScheduleController(AutoScheduleService auto, OpenShiftService open) {
		this.auto = auto;
		this.open = open;
	}

	/* ── Patterns ── */

	@GetMapping("/patterns")
	public PatternsView patterns(@AuthenticationPrincipal UserPrincipal p) {
		return auto.patterns(p);
	}

	@PostMapping("/patterns")
	@ResponseStatus(HttpStatus.CREATED)
	public PatternView createPattern(@AuthenticationPrincipal UserPrincipal p, @RequestBody PatternRequest body) {
		return auto.createPattern(p, body);
	}

	@PutMapping("/patterns/{id}")
	public PatternView updatePattern(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody PatternRequest body) {
		return auto.updatePattern(p, id, body);
	}

	@DeleteMapping("/patterns/{id}")
	public Map<String, Integer> deletePattern(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return Map.of("removedShifts", auto.deletePattern(p, id));
	}

	/* ── Availability ── */

	@GetMapping("/availability")
	public List<AvailabilityView> availability(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) UUID userId) {
		return auto.availability(p, userId);
	}

	@PostMapping("/availability")
	@ResponseStatus(HttpStatus.CREATED)
	public AvailabilityView addAvailability(@AuthenticationPrincipal UserPrincipal p, @RequestBody AvailabilityRequest body) {
		return auto.addAvailability(p, body);
	}

	@DeleteMapping("/availability/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteAvailability(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		auto.deleteAvailability(p, id);
	}

	/* ── Publishing and rules ── */

	@PostMapping("/publish")
	public PublishResult publish(@AuthenticationPrincipal UserPrincipal p, @RequestBody PublishRequest body) {
		return auto.publish(p, body.from(), body.to());
	}

	@GetMapping("/rules")
	public ScheduleRulesView rules(@AuthenticationPrincipal UserPrincipal p) {
		return auto.rules(p);
	}

	@PutMapping("/rules")
	public ScheduleRulesView saveRules(@AuthenticationPrincipal UserPrincipal p, @RequestBody ScheduleRulesRequest body) {
		return auto.saveRules(p, body);
	}

	/* ── Open shifts ── */

	@PostMapping("/open")
	@ResponseStatus(HttpStatus.CREATED)
	public OpenShiftView createOpen(@AuthenticationPrincipal UserPrincipal p, @RequestBody OpenShiftRequest body) {
		return open.create(p, body);
	}

	@PutMapping("/open/{id}")
	public OpenShiftView updateOpen(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody OpenShiftRequest body) {
		return open.update(p, id, body);
	}

	@DeleteMapping("/open/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void cancelOpen(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		open.cancel(p, id);
	}

	@GetMapping("/open/{id}/candidates")
	public CandidatesView candidates(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return open.candidates(p, id);
	}

	@PostMapping("/open/{id}/assign")
	public OpenShiftView assign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody AssignRequest body) {
		return open.assign(p, id, body.userId());
	}

	@PostMapping("/open/auto-fill")
	public AutoFillResult autoFill(@AuthenticationPrincipal UserPrincipal p, @RequestBody AutoFillRequest body) {
		return open.autoFill(p, body.from(), body.to());
	}

	@PostMapping("/open/{id}/pick-up")
	public TradeView pickUp(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return open.pickUp(p, id);
	}

	/* ── Trades ── */

	@PostMapping("/{shiftId}/give-away")
	public TradeView giveAway(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID shiftId,
			@RequestBody(required = false) GiveAwayRequest body) {
		return open.giveAway(p, shiftId, body);
	}

	@PostMapping("/trades/{id}/take")
	public TradeView take(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return open.take(p, id);
	}

	@PostMapping("/trades/{id}/approve")
	public TradeView approve(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) DecideTradeRequest body) {
		return open.approve(p, id, body == null ? null : body.note());
	}

	@PostMapping("/trades/{id}/deny")
	public TradeView deny(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) DecideTradeRequest body) {
		return open.deny(p, id, body == null ? null : body.note());
	}

	@DeleteMapping("/trades/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void cancelTrade(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		open.cancelTrade(p, id);
	}
}
