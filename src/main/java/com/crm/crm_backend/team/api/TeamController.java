package com.crm.crm_backend.team.api;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.team.api.TeamDtos.AuditResponse;
import com.crm.crm_backend.team.api.TeamDtos.InviteRequest;
import com.crm.crm_backend.team.api.TeamDtos.InviteResponse;
import com.crm.crm_backend.team.api.TeamDtos.LinkableRecord;
import com.crm.crm_backend.team.api.TeamDtos.MemberResponse;
import com.crm.crm_backend.team.api.TeamDtos.MemberUpdateRequest;
import com.crm.crm_backend.team.api.TeamDtos.TeamOverview;
import com.crm.crm_backend.team.application.TeamService;

import jakarta.validation.Valid;

/** Team access management. Every endpoint needs the "team" permission (owner and admin). */
@RestController
@RequestMapping("/api/v1/team")
public class TeamController {

	private final TeamService service;

	public TeamController(TeamService service) {
		this.service = service;
	}

	@GetMapping
	public TeamOverview overview(@AuthenticationPrincipal UserPrincipal p) {
		return service.overview(p);
	}

	@GetMapping("/records")
	public List<LinkableRecord> records(@AuthenticationPrincipal UserPrincipal p) {
		return service.linkableRecords(p);
	}

	@GetMapping("/history")
	public List<AuditResponse> history(@AuthenticationPrincipal UserPrincipal p) {
		return service.history(p);
	}

	@PostMapping("/invites")
	public InviteResponse invite(@AuthenticationPrincipal UserPrincipal p, @Valid @RequestBody InviteRequest r) {
		return service.invite(p, r);
	}

	@PostMapping("/invites/{id}/resend")
	public InviteResponse resend(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return service.resend(p, id);
	}

	@DeleteMapping("/invites/{id}")
	public ResponseEntity<Void> cancel(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		service.cancel(p, id);
		return ResponseEntity.noContent().build();
	}

	@PutMapping("/members/{userId}")
	public MemberResponse update(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID userId,
			@Valid @RequestBody MemberUpdateRequest r) {
		return service.updateMember(p, userId, r);
	}

	@GetMapping("/security")
	public TeamDtos.SecuritySettings security(@AuthenticationPrincipal UserPrincipal p) {
		return service.security(p);
	}

	@PutMapping("/security")
	public TeamDtos.SecuritySettings updateSecurity(@AuthenticationPrincipal UserPrincipal p, @RequestBody TeamDtos.SecurityUpdate body) {
		return service.updateSecurity(p, body);
	}

	@PostMapping("/members/{userId}/two-step/reset")
	public ResponseEntity<Void> resetTwoStep(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID userId) {
		service.resetTwoStep(p, userId);
		return ResponseEntity.noContent().build();
	}

	@DeleteMapping("/members/{userId}")
	public ResponseEntity<Void> remove(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID userId) {
		service.removeMember(p, userId);
		return ResponseEntity.noContent().build();
	}
}
