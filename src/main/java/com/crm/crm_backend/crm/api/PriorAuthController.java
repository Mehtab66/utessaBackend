package com.crm.crm_backend.crm.api;

import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.AnswersBody;
import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.Info;
import com.crm.crm_backend.crm.api.dto.PriorAuthDtos.StartBody;
import com.crm.crm_backend.crm.application.PriorAuthService;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

/** Prior authorization tests in Availity's sandbox, opened from a referral. */
@RestController
@RequestMapping("/api/v1/crm/prior-auth/referrals/{referralId}")
public class PriorAuthController {

	private final PriorAuthService service;

	public PriorAuthController(PriorAuthService service) {
		this.service = service;
	}

	@GetMapping
	public Info info(@AuthenticationPrincipal UserPrincipal who, @PathVariable UUID referralId) {
		return service.info(who, referralId);
	}

	/** Is an authorization needed? */
	@PostMapping
	public Info start(@AuthenticationPrincipal UserPrincipal who, @PathVariable UUID referralId, @Valid @RequestBody StartBody body) {
		return service.start(who, referralId, body.story());
	}

	@PostMapping("/{id}/questions")
	public Info questions(@AuthenticationPrincipal UserPrincipal who, @PathVariable UUID referralId, @PathVariable UUID id) {
		return service.questions(who, referralId, id);
	}

	@PostMapping("/{id}/submit")
	public Info submit(@AuthenticationPrincipal UserPrincipal who, @PathVariable UUID referralId, @PathVariable UUID id, @Valid @RequestBody AnswersBody body) {
		return service.submit(who, referralId, id, body.answers());
	}

	@PostMapping("/{id}/status")
	public Info status(@AuthenticationPrincipal UserPrincipal who, @PathVariable UUID referralId, @PathVariable UUID id) {
		return service.status(who, referralId, id);
	}
}
