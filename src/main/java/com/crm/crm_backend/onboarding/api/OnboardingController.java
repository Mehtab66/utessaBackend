package com.crm.crm_backend.onboarding.api;

import java.util.Set;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.identity.api.dto.MeResponse;
import com.crm.crm_backend.identity.application.AuthService;
import com.crm.crm_backend.onboarding.api.dto.ToursSeenRequest;
import com.crm.crm_backend.onboarding.api.dto.WelcomeRequest;
import com.crm.crm_backend.onboarding.application.ToursSeen;
import com.crm.crm_backend.shared.security.UserPrincipal;

@RestController
@RequestMapping("/api/v1/onboarding")
public class OnboardingController {

	private final AuthService authService;
	private final ToursSeen toursSeen;

	public OnboardingController(AuthService authService, ToursSeen toursSeen) {
		this.authService = authService;
		this.toursSeen = toursSeen;
	}

	/** Marks welcome tours as seen for the signed-in person; returns every tour they've seen. */
	@PostMapping("/tours")
	public Set<String> toursSeen(
			@AuthenticationPrincipal UserPrincipal principal,
			@RequestBody ToursSeenRequest request
	) {
		return toursSeen.mark(principal.userId(), request.tours());
	}

	@PatchMapping("/welcome")
	public MeResponse welcome(
			@AuthenticationPrincipal UserPrincipal principal,
			@RequestBody WelcomeRequest request
	) {
		return authService.completeWelcome(
				principal,
				request.orgType(),
				request.ehrName(),
				request.enabledServices()
		);
	}
}
