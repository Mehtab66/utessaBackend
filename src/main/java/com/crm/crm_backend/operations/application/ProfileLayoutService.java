package com.crm.crm_backend.operations.application;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.operations.api.dto.OpsDtos.ProfileLayoutResponse;
import com.crm.crm_backend.operations.domain.ProfileLayout;
import com.crm.crm_backend.operations.infrastructure.ProfileLayoutRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * The folder tree a practice designs for its provider and staff profile pages. The page builds the default
 * tree itself; this only stores the practice's version, after checking its shape and size.
 */
@Service
public class ProfileLayoutService {

	static final int MAX_DEPTH = 3;
	static final int MAX_NODES = 300;
	private static final Pattern COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
	private static final Pattern ICON = Pattern.compile("^[a-zA-Z]{1,30}$");
	private static final Pattern ID = Pattern.compile("^[A-Za-z0-9:_-]{1,80}$");
	private static final Set<String> SCOPES = Set.of("PROVIDER", "STAFF");

	private final OpsSupport ops;
	private final ProfileLayoutRepository repository;

	public ProfileLayoutService(OpsSupport ops, ProfileLayoutRepository repository) {
		this.ops = ops;
		this.repository = repository;
	}

	@Transactional(readOnly = true)
	public ProfileLayoutResponse get(UserPrincipal principal, String scope) {
		String s = requireScope(principal, scope);
		return repository.findByOrganizationIdAndScope(ops.orgId(), s)
				.map(l -> new ProfileLayoutResponse(s, l.getLayout(), true, l.getUpdatedBy(), l.getUpdatedAt()))
				.orElse(new ProfileLayoutResponse(s, null, true, null, null));
	}

	@Transactional
	public ProfileLayoutResponse save(UserPrincipal principal, String scope, Map<String, Object> layout) {
		String s = requireScope(principal, scope);
		Map<String, Object> clean = new LinkedHashMap<>();
		clean.put("version", 1);
		int[] count = {0};
		clean.put("nodes", nodes(layout == null ? null : layout.get("nodes"), 1, count));
		ProfileLayout l = repository.findByOrganizationIdAndScope(ops.orgId(), s).orElseGet(ProfileLayout::new);
		l.setScope(s);
		l.setLayout(clean);
		l.setUpdatedBy(ops.actorName(principal));
		ProfileLayout saved = repository.save(l);
		return new ProfileLayoutResponse(s, saved.getLayout(), true, saved.getUpdatedBy(), saved.getUpdatedAt());
	}

	/** Back to the default layout. */
	@Transactional
	public ProfileLayoutResponse reset(UserPrincipal principal, String scope) {
		String s = requireScope(principal, scope);
		repository.findByOrganizationIdAndScope(ops.orgId(), s).ifPresent(repository::delete);
		return new ProfileLayoutResponse(s, null, true, null, null);
	}

	private String requireScope(UserPrincipal principal, String scope) {
		String s = scope == null ? "" : scope.trim().toUpperCase();
		if (!SCOPES.contains(s)) {
			throw ApiException.badRequest("Scope must be PROVIDER or STAFF.");
		}
		ops.require(principal, "PROVIDER".equals(s) ? OpsSupport.CREDS : OpsSupport.STAFF);
		return s;
	}

	/** Copies only the known keys of each node, checking types, lengths, depth and the total count. */
	private List<Map<String, Object>> nodes(Object raw, int depth, int[] count) {
		if (raw == null) {
			return new ArrayList<>();
		}
		if (!(raw instanceof List<?> list)) {
			throw ApiException.badRequest("The layout is not valid.");
		}
		List<Map<String, Object>> out = new ArrayList<>();
		for (Object o : list) {
			if (!(o instanceof Map<?, ?> n)) {
				throw ApiException.badRequest("The layout is not valid.");
			}
			if (++count[0] > MAX_NODES) {
				throw ApiException.badRequest("The layout can hold up to " + MAX_NODES + " folders and sections.");
			}
			String type = str(n.get("type"), 20);
			String id = str(n.get("id"), 80);
			if (id == null || !ID.matcher(id).matches()) {
				throw ApiException.badRequest("Every folder and section needs a valid id.");
			}
			Map<String, Object> c = new LinkedHashMap<>();
			c.put("id", id);
			c.put("type", type);
			c.put("hidden", Boolean.TRUE.equals(n.get("hidden")));
			if ("folder".equals(type)) {
				if (depth > MAX_DEPTH) {
					throw ApiException.badRequest("Folders can go up to " + MAX_DEPTH + " levels deep.");
				}
				String name = str(n.get("name"), 80);
				if (name == null) {
					throw ApiException.badRequest("Every folder needs a name.");
				}
				c.put("name", name);
				String color = str(n.get("color"), 7);
				if (color != null && COLOR.matcher(color).matches()) {
					c.put("color", color);
				}
				String icon = str(n.get("icon"), 30);
				if (icon != null && ICON.matcher(icon).matches()) {
					c.put("icon", icon);
				}
				c.put("open", !Boolean.FALSE.equals(n.get("open")));
				c.put("children", nodes(n.get("children"), depth + 1, count));
			} else if ("section".equals(type)) {
				String ref = str(n.get("ref"), 80);
				if (ref == null || !ID.matcher(ref).matches()) {
					throw ApiException.badRequest("Every section needs a valid reference.");
				}
				c.put("ref", ref);
				String label = str(n.get("label"), 80);
				if (label != null) {
					c.put("label", label);
				}
				String description = str(n.get("description"), 300);
				if (description != null) {
					c.put("description", description);
				}
			} else {
				throw ApiException.badRequest("Each item must be a folder or a section.");
			}
			out.add(c);
		}
		return out;
	}

	private static String str(Object v, int max) {
		if (v == null) {
			return null;
		}
		String s = String.valueOf(v).trim();
		if (s.isEmpty()) {
			return null;
		}
		if (s.length() > max) {
			throw ApiException.badRequest("A name or description is too long (max " + max + " characters).");
		}
		return s;
	}
}
