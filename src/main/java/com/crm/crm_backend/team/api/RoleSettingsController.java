package com.crm.crm_backend.team.api;

import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.team.application.RoleSettingsService;
import com.crm.crm_backend.team.application.RoleSettingsService.RoleSettings;

/** Roles and permissions settings (owner and admin). */
@RestController
@RequestMapping("/api/v1/team/roles")
public class RoleSettingsController {

	public record RolePermissionsRequest(List<String> permissions) {
	}

	private final RoleSettingsService service;

	public RoleSettingsController(RoleSettingsService service) {
		this.service = service;
	}

	@GetMapping
	public RoleSettings get(@AuthenticationPrincipal UserPrincipal p) {
		return service.get(p);
	}

	/** Customize roles panel: add, rename, reorder, hide and delete roles. */
	@PutMapping("/layout")
	public RoleSettings saveLayout(@AuthenticationPrincipal UserPrincipal p,
			@RequestBody RoleSettingsService.LayoutRequest r) {
		return service.saveLayout(p, r);
	}

	@DeleteMapping("/layout")
	public RoleSettings resetLayout(@AuthenticationPrincipal UserPrincipal p) {
		return service.resetLayout(p);
	}

	@PutMapping("/{role}")
	public RoleSettings update(@AuthenticationPrincipal UserPrincipal p, @PathVariable String role,
			@RequestBody RolePermissionsRequest r) {
		return service.update(p, role, r.permissions());
	}

	@DeleteMapping("/{role}")
	public RoleSettings reset(@AuthenticationPrincipal UserPrincipal p, @PathVariable String role) {
		return service.reset(p, role);
	}
}
