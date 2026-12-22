package com.crm.crm_backend.crm.api;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.crm.api.dto.NetworkDtos.CodeBody;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.DirectoryPractice;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.MyPractice;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.NpiBody;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.PartnerId;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.PracticeBody;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.PracticeCheck;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.ReasonBody;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.RegistryPractice;
import com.crm.crm_backend.crm.api.dto.NetworkDtos.WaitingReferral;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.WaitingOpened;
import com.crm.crm_backend.crm.application.NetworkPractices;
import com.crm.crm_backend.crm.application.OutsideReferralService;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

/** The Utessa referral network: our own place in it, the directory, and the checks by Utessa staff. */
@RestController
public class NetworkController {

	private static final String CRM = "/api/v1/crm/network";
	private static final String PLATFORM = "/api/v1/platform/practice-checks";

	private final NetworkPractices practices;
	private final OutsideReferralService outside;

	public NetworkController(NetworkPractices practices, OutsideReferralService outside) {
		this.practices = practices;
		this.outside = outside;
	}

	@GetMapping(CRM + "/me")
	public MyPractice mine(@AuthenticationPrincipal UserPrincipal principal) {
		return practices.mine(principal);
	}

	@GetMapping(CRM + "/waiting")
	public List<WaitingReferral> waiting(@AuthenticationPrincipal UserPrincipal principal) {
		return practices.waiting(principal);
	}

	/** Starts a short session for one waiting referral. The page then uses the same calls as the secure link. */
	@PostMapping(CRM + "/waiting/{id}/open")
	public ResponseEntity<WaitingOpened> openWaiting(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(outside.openInside(principal, id));
	}

	@PostMapping(CRM + "/lookup")
	public RegistryPractice lookup(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody NpiBody body) {
		return practices.lookup(principal, body.npi());
	}

	@PutMapping(CRM + "/me")
	public MyPractice save(@AuthenticationPrincipal UserPrincipal principal, @Valid @RequestBody PracticeBody body) {
		return practices.save(principal, body);
	}

	@PostMapping(CRM + "/me/new-code")
	public MyPractice newCode(@AuthenticationPrincipal UserPrincipal principal) {
		return practices.newCode(principal);
	}

	@GetMapping(CRM + "/practices")
	public List<DirectoryPractice> directory(@AuthenticationPrincipal UserPrincipal principal, @RequestParam(required = false) String q,
			@RequestParam(required = false) String state) {
		return practices.directory(principal, q, state);
	}

	@PostMapping(CRM + "/practices/{id}/partner")
	public PartnerId addPartner(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id) {
		return new PartnerId(practices.addPartner(principal, id));
	}

	// ── Utessa staff ────────────────────────────────────────────────────

	@GetMapping(PLATFORM)
	public List<PracticeCheck> checks(@AuthenticationPrincipal UserPrincipal principal) {
		return practices.checks(principal);
	}

	@PostMapping(PLATFORM + "/{id}/approve")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void approve(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody CodeBody body) {
		practices.approve(principal, id, body.code());
	}

	@PostMapping(PLATFORM + "/{id}/reject")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void reject(@AuthenticationPrincipal UserPrincipal principal, @PathVariable UUID id, @Valid @RequestBody ReasonBody body) {
		practices.reject(principal, id, body.reason());
	}
}
