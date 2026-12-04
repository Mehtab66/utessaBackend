package com.crm.crm_backend.operations.api;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.operations.api.dto.OpsDtos.ProfileLayoutRequest;
import com.crm.crm_backend.operations.api.dto.OpsDtos.ProfileLayoutResponse;
import com.crm.crm_backend.operations.application.ProfileLayoutService;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.validation.Valid;

/** The practice's folder layout for provider and staff profiles. */
@RestController
@RequestMapping("/api/v1/operations/profile-layouts")
public class ProfileLayoutController {

	private final ProfileLayoutService service;

	public ProfileLayoutController(ProfileLayoutService service) {
		this.service = service;
	}

	@GetMapping("/{scope}")
	public ProfileLayoutResponse get(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String scope) {
		return service.get(principal, scope);
	}

	@PutMapping("/{scope}")
	public ProfileLayoutResponse save(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String scope, @Valid @RequestBody ProfileLayoutRequest body) {
		return service.save(principal, scope, body.layout());
	}

	@DeleteMapping("/{scope}")
	public ProfileLayoutResponse reset(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String scope) {
		return service.reset(principal, scope);
	}
}
