package com.crm.crm_backend.operations.api;

import java.util.Optional;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.operations.application.OfficialChecks;
import com.crm.crm_backend.operations.application.OfficialChecks.CaqhRequest;
import com.crm.crm_backend.operations.application.OfficialChecks.Overview;
import com.crm.crm_backend.operations.application.OfficialChecks.PersonDetail;
import com.crm.crm_backend.operations.application.OfficialChecks.RecordRequest;
import com.crm.crm_backend.operations.application.OfficialChecks.ReviewRequest;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** NPI, OIG and SAM.gov checks, CAQH dates and checks recorded by hand. */
@RestController
@RequestMapping("/api/v1/operations")
public class OfficialChecksController {

	private final OfficialChecks checks;

	public OfficialChecksController(OfficialChecks checks) {
		this.checks = checks;
	}

	@GetMapping("/checks")
	public Overview overview(@AuthenticationPrincipal UserPrincipal principal) {
		return checks.overview(principal);
	}

	@GetMapping("/checks/people/{staffId}")
	public PersonDetail detail(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID staffId) {
		return checks.detail(principal, staffId);
	}

	@PostMapping("/checks/people/{staffId}/run")
	public PersonDetail run(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID staffId) {
		return checks.runNow(principal, staffId);
	}

	@PostMapping("/checks/people/{staffId}/record")
	public PersonDetail record(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID staffId, @RequestBody RecordRequest body) {
		return checks.record(principal, staffId, body);
	}

	@PostMapping("/checks/people/{staffId}/caqh")
	public PersonDetail caqh(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID staffId, @RequestBody CaqhRequest body) {
		return checks.attest(principal, staffId, body);
	}

	@PostMapping("/checks/findings/{id}/review")
	public PersonDetail review(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @RequestBody ReviewRequest body) {
		return checks.review(principal, id, body);
	}

	/** 404 when the registry does not know the number. */
	@GetMapping("/npi/{npi}")
	public ResponseEntity<NpiResult> npi(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String npi) {
		return ResponseEntity.of(Optional.ofNullable(checks.lookUp(principal, npi)));
	}
}
