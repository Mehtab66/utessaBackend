package com.crm.crm_backend.tablelayout;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.tablelayout.TableLayoutController.ColumnsRequest;
import com.crm.crm_backend.tablelayout.TableLayoutService.LayoutView;

/** Columns for platform admin tables: one set for the whole platform, read and changed by super admins. */
@RestController
@RequestMapping("/api/v1/platform/table-layouts/{table}")
public class PlatformTableLayoutController {

	private final TableLayoutService service;

	public PlatformTableLayoutController(TableLayoutService service) {
		this.service = service;
	}

	@GetMapping
	public LayoutView get(@AuthenticationPrincipal UserPrincipal p, @PathVariable String table) {
		return service.getPlatform(p, table);
	}

	@PutMapping
	public LayoutView save(@AuthenticationPrincipal UserPrincipal p, @PathVariable String table, @RequestBody ColumnsRequest r) {
		return service.savePlatform(p, table, r == null ? null : r.columns());
	}

	@DeleteMapping
	public LayoutView reset(@AuthenticationPrincipal UserPrincipal p, @PathVariable String table) {
		return service.resetPlatform(p, table);
	}
}
