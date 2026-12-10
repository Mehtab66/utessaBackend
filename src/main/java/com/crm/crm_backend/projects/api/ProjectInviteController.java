package com.crm.crm_backend.projects.api;

import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.projects.application.ProjectInviteService;
import com.crm.crm_backend.projects.application.ProjectInviteService.InviteRequest;
import com.crm.crm_backend.projects.application.ProjectInviteService.InviteResult;
import com.crm.crm_backend.projects.application.ProjectInviteService.InvitesView;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Invite people to a project by email. */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/invites")
public class ProjectInviteController {

	private final ProjectInviteService service;

	public ProjectInviteController(ProjectInviteService service) {
		this.service = service;
	}

	@GetMapping
	public InvitesView list(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId) {
		return service.list(p, projectId);
	}

	@PostMapping
	public InviteResult invite(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId, @RequestBody InviteRequest r) {
		return service.invite(p, projectId, r);
	}

	@DeleteMapping("/{inviteId}")
	public InvitesView cancel(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID projectId, @PathVariable UUID inviteId) {
		return service.cancel(p, projectId, inviteId);
	}
}
