package com.crm.crm_backend.tablelayout;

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
import com.crm.crm_backend.tablelayout.TableLayoutService.LayoutView;

/** The practice's columns for a list table. Anyone who can open the table reads them; owner and admin change them. */
@RestController
@RequestMapping("/api/v1/table-layouts/{table}")
public class TableLayoutController {

	public record ColumnsRequest(List<String> columns) {
	}

	private final TableLayoutService service;

	public TableLayoutController(TableLayoutService service) {
		this.service = service;
	}

	@GetMapping
	public LayoutView get(@AuthenticationPrincipal UserPrincipal p, @PathVariable String table) {
		return service.get(p, table);
	}

	@PutMapping
	public LayoutView save(@AuthenticationPrincipal UserPrincipal p, @PathVariable String table, @RequestBody ColumnsRequest r) {
		return service.save(p, table, r == null ? null : r.columns());
	}

	@DeleteMapping
	public LayoutView reset(@AuthenticationPrincipal UserPrincipal p, @PathVariable String table) {
		return service.reset(p, table);
	}
}
