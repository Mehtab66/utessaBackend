package com.crm.crm_backend.operations.api;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.operations.api.dto.StaffDtos.StaffResponse;
import com.crm.crm_backend.operations.application.StaffService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** The signed-in provider's own record, for addresses that do not include a provider id. */
@RestController
public class ProviderMeController {

	private final StaffService staffService;

	public ProviderMeController(StaffService staffService) {
		this.staffService = staffService;
	}

	@GetMapping("/api/v1/me")
	public StaffResponse me(@AuthenticationPrincipal UserPrincipal principal) {
		return staffService.own(principal);
	}
}
