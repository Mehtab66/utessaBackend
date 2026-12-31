package com.crm.crm_backend.crm.api;

import java.util.List;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.crm.api.dto.InsuranceDtos.AccountBody;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.CheckBody;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.CoverageBody;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.InsuranceInfo;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.Settings;
import com.crm.crm_backend.crm.api.dto.InsuranceDtos.SettingsBody;
import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.Access;
import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.AccessBody;
import com.crm.crm_backend.crm.application.AccessLog;
import com.crm.crm_backend.crm.application.AvailityAccounts;
import com.crm.crm_backend.crm.application.EligibilityChecks;
import com.crm.crm_backend.crm.application.EligibilityClient.Payer;
import com.crm.crm_backend.crm.application.InsuranceService;
import com.crm.crm_backend.crm.application.PriorAuthService;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

/** A patient's insurance and the checks with the insurer. Changing and checking is logged. */
@RestController
@RequestMapping("/api/v1/crm/insurance")
public class InsuranceController {

	private final InsuranceService insurance;
	private final EligibilityChecks checks;
	private final AccessLog access;
	private final AvailityAccounts accounts;
	private final PriorAuthService priorAuth;

	public InsuranceController(InsuranceService insurance, EligibilityChecks checks, AccessLog access, AvailityAccounts accounts, PriorAuthService priorAuth) {
		this.insurance = insurance;
		this.checks = checks;
		this.access = access;
		this.accounts = accounts;
		this.priorAuth = priorAuth;
	}

	@GetMapping("/patients/{id}")
	public InsuranceInfo info(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @RequestParam(required = false) UUID referralId) {
		return checks.info(principal, id, referralId);
	}

	@PutMapping("/patients/{id}/{rank}")
	public InsuranceInfo save(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @PathVariable String rank, @Valid @RequestBody CoverageBody body) {
		insurance.save(principal, id, rank, body);
		access.write(principal, "CHANGE", "PATIENT", id, body.referralId(), id, "Changed the insurance");
		return checks.info(principal, id, body.referralId());
	}

	@DeleteMapping("/patients/{id}/SECONDARY")
	public InsuranceInfo removeSecondary(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @RequestParam(required = false) UUID referralId) {
		insurance.removeSecondary(principal, id);
		access.write(principal, "CHANGE", "PATIENT", id, referralId, id, "Removed the second insurance");
		return checks.info(principal, id, referralId);
	}

	@PostMapping("/patients/{id}/checks")
	public InsuranceInfo check(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody CheckBody body) {
		checks.ask(principal, id, body.rank(), body.referralId());
		access.write(principal, "SEND", "PATIENT", id, body.referralId(), id, "Asked the insurer about the coverage");
		return checks.info(principal, id, body.referralId());
	}

	@GetMapping("/payers")
	public List<Payer> payers(@AuthenticationPrincipal UserPrincipal principal, @RequestParam String q) {
		return checks.payers(principal, q);
	}

	@GetMapping("/settings")
	public Settings settings(@AuthenticationPrincipal UserPrincipal principal) {
		return insurance.settings(principal);
	}

	@PutMapping("/settings")
	public Settings saveSettings(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody SettingsBody body) {
		return insurance.saveSettings(principal, body);
	}

	/** The practice's own Availity account. */
	@PutMapping("/account")
	public Settings connect(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody AccountBody body) {
		accounts.connect(principal, body);
		return insurance.settings(principal);
	}

	/** Can the practice's live keys use prior authorization with this insurer? */
	@PostMapping("/account/prior-auth-access")
	public Access priorAuthAccess(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody AccessBody body) {
		return priorAuth.access(principal, body.payerId());
	}

	@DeleteMapping("/account")
	public Settings disconnect(@AuthenticationPrincipal UserPrincipal principal) {
		accounts.disconnect(principal);
		return insurance.settings(principal);
	}
}
