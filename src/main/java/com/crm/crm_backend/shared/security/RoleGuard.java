package com.crm.crm_backend.shared.security;

import java.util.Set;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.tenant.TenantContext;

/**
 * Strict role-based access check. The permissions come from the practice's saved role settings
 * (loaded for the request by {@link JwtAuthFilter}), or from the built-in defaults in
 * {@link PermissionCatalog} when the practice never changed them.
 */
public final class RoleGuard {

	private RoleGuard() {
	}

	public static void requireOrgAccess(UserPrincipal principal, String permission) {
		requireMember(principal);
		if (!permissionsOf(principal).contains(permission)) {
			throw ApiException.forbidden("Your role cannot access this area.");
		}
	}

	/** Passes when the role holds at least one of the permissions. */
	public static void requireAny(UserPrincipal principal, String... permissions) {
		requireMember(principal);
		Set<String> mine = permissionsOf(principal);
		for (String p : permissions) {
			if (mine.contains(p)) {
				return;
			}
		}
		throw ApiException.forbidden("Your role cannot access this area.");
	}

	public static boolean has(UserPrincipal principal, String permission) {
		if (principal == null || principal.superAdmin() || principal.organizationId() == null) {
			return false;
		}
		return permissionsOf(principal).contains(permission);
	}

	/** The signed-in person's permissions: the practice's settings for their role, else the defaults. */
	public static Set<String> permissionsOf(UserPrincipal principal) {
		String role = principal.role() == null ? "MEMBER" : principal.role().toUpperCase();
		Set<String> loaded = TenantContext.getPermissions();
		if (loaded != null && principal.organizationId() != null
				&& principal.organizationId().equals(TenantContext.getOrganizationId())
				&& role.equals(TenantContext.getRole())) {
			return loaded;
		}
		return PermissionCatalog.defaults(role);
	}

	private static void requireMember(UserPrincipal principal) {
		if (principal == null) {
			throw ApiException.unauthorized("Not authenticated.");
		}
		if (principal.superAdmin()) {
			throw ApiException.forbidden("Platform super admins cannot access practice data without an impersonation session.");
		}
		if (principal.organizationId() == null) {
			throw ApiException.forbidden("No practice organization on this session.");
		}
	}
}
