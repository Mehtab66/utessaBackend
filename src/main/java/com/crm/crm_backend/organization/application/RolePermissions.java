package com.crm.crm_backend.organization.application;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

import com.crm.crm_backend.organization.domain.PracticeRole;
import com.crm.crm_backend.organization.domain.RolePermissionSetting;
import com.crm.crm_backend.organization.infrastructure.PracticeRoleRepository;
import com.crm.crm_backend.organization.infrastructure.RolePermissionSettingRepository;
import com.crm.crm_backend.shared.security.PermissionCatalog;

/**
 * The practice's effective permissions for each role: its saved settings, or the built-in defaults.
 * Cached per practice for a few seconds and evicted the moment the settings are saved.
 */
@Service
public class RolePermissions {

	private static final Duration TTL = Duration.ofSeconds(30);

	private record Cached(Map<String, Set<String>> editable, Map<UUID, Set<String>> custom, Instant at) {
	}

	private final RolePermissionSettingRepository repository;
	private final PracticeRoleRepository practiceRoles;
	private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

	public RolePermissions(RolePermissionSettingRepository repository, PracticeRoleRepository practiceRoles) {
		this.repository = repository;
		this.practiceRoles = practiceRoles;
	}

	/**
	 * Full permission set of one person: their added role's pages when they have one, else their
	 * built-in role's. An added role never gets the owner/admin-only rights.
	 */
	public Set<String> effective(UUID orgId, String role, UUID customRoleId) {
		if (customRoleId != null) {
			Set<String> custom = load(orgId).custom().get(customRoleId);
			if (custom != null) {
				return PermissionCatalog.effective("CUSTOM", custom);
			}
		}
		return effective(orgId, role);
	}

	/** Editable part of each role the practice added, by id. */
	public Map<UUID, Set<String>> custom(UUID orgId) {
		return load(orgId).custom();
	}

	/** Full permission set of a role in a practice (always-on and owner/admin keys included). */
	public Set<String> effective(UUID orgId, String role) {
		return PermissionCatalog.effective(role, editable(orgId).getOrDefault(role, PermissionCatalog.defaultEditable(role)));
	}

	/** Editable part of every role in a practice, in catalog role order. */
	public Map<String, Set<String>> editable(UUID orgId) {
		return load(orgId).editable();
	}

	private Cached load(UUID orgId) {
		Instant now = Instant.now();
		Cached c = cache.get(orgId);
		if (c != null && c.at().plus(TTL).isAfter(now)) {
			return c;
		}
		Map<String, Set<String>> saved = new LinkedHashMap<>();
		for (RolePermissionSetting s : repository.findByOrganizationId(orgId)) {
			saved.put(s.getRole(), Set.copyOf(new HashSet<>(s.getPermissions())));
		}
		Map<String, Set<String>> out = new LinkedHashMap<>();
		for (String role : PermissionCatalog.ROLES) {
			Set<String> keys = "OWNER".equals(role) ? PermissionCatalog.EDITABLE
					: saved.getOrDefault(role, PermissionCatalog.defaultEditable(role));
			out.put(role, Set.copyOf(keys));
		}
		Map<UUID, Set<String>> custom = new LinkedHashMap<>();
		for (PracticeRole r : practiceRoles.findByOrganizationId(orgId)) {
			if (!r.isBuiltIn()) {
				custom.put(r.getId(), Set.copyOf(new HashSet<>(r.getPermissions())));
			}
		}
		Cached fresh = new Cached(out, custom, now);
		cache.put(orgId, fresh);
		return fresh;
	}

	/** Roles whose saved settings differ from the built-in default. */
	public Set<String> customized(UUID orgId) {
		Set<String> out = new HashSet<>();
		editable(orgId).forEach((role, keys) -> {
			if (!keys.equals(PermissionCatalog.defaultEditable(role))) {
				out.add(role);
			}
		});
		return out;
	}

	public void evict(UUID orgId) {
		cache.remove(orgId);
	}
}
