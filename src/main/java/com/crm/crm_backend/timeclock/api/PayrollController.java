package com.crm.crm_backend.timeclock.api;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixDecision;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixRequest;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.FixView;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PayrollIdRequest;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PayrollRulesRequest;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PayrollRulesView;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PeriodRequest;
import com.crm.crm_backend.timeclock.api.dto.PayrollDtos.PeriodView;
import com.crm.crm_backend.timeclock.application.FixService;
import com.crm.crm_backend.timeclock.application.PayPeriodService;

/** Time fix requests, payroll rules, closing pay periods and payroll employee IDs. */
@RestController
@RequestMapping("/api/v1/timeclock")
public class PayrollController {

	private final FixService fixes;
	private final PayPeriodService periods;

	public PayrollController(FixService fixes, PayPeriodService periods) {
		this.fixes = fixes;
		this.periods = periods;
	}

	/* ── Time fixes ─────────────────────────────────────────────────── */

	@GetMapping("/fixes")
	public List<FixView> fixes(@AuthenticationPrincipal UserPrincipal p) {
		return fixes.list(p);
	}

	@PostMapping("/fixes")
	@ResponseStatus(HttpStatus.CREATED)
	public FixView requestFix(@AuthenticationPrincipal UserPrincipal p, @RequestBody FixRequest body) {
		return fixes.request(p, body);
	}

	@PostMapping("/fixes/{id}/approve")
	public FixView approveFix(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody(required = false) FixDecision body) {
		return fixes.approve(p, id, body);
	}

	@PostMapping("/fixes/{id}/deny")
	public FixView denyFix(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody(required = false) FixDecision body) {
		return fixes.deny(p, id, body);
	}

	@DeleteMapping("/fixes/{id}")
	public FixView cancelFix(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return fixes.cancel(p, id);
	}

	/* ── Payroll rules and periods ──────────────────────────────────── */

	@GetMapping("/payroll/rules")
	public PayrollRulesView rules(@AuthenticationPrincipal UserPrincipal p) {
		return periods.rules(p);
	}

	@PutMapping("/payroll/rules")
	public PayrollRulesView saveRules(@AuthenticationPrincipal UserPrincipal p, @RequestBody PayrollRulesRequest body) {
		return periods.saveRules(p, body);
	}

	@PostMapping("/payroll/close")
	public PeriodView close(@AuthenticationPrincipal UserPrincipal p, @RequestBody PeriodRequest body) {
		return periods.close(p, body == null ? null : body.periodStart());
	}

	@PostMapping("/payroll/reopen")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void reopen(@AuthenticationPrincipal UserPrincipal p, @RequestBody PeriodRequest body) {
		periods.reopen(p, body == null ? null : body.periodStart());
	}

	@PutMapping("/payroll/ids/{userId}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void setPayrollId(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID userId,
			@RequestBody(required = false) PayrollIdRequest body) {
		periods.setPayrollId(p, userId, body);
	}
}
