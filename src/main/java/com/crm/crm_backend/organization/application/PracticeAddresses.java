package com.crm.crm_backend.organization.application;

import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The web address of each practice, like {@code https://smith-clinic.utessa.com}, for links that bring its people
 * back into the app. {@code app.practice-url} holds the pattern with a {@code *} for the practice's short name; when
 * it is empty every link uses the main address. The address is only a label, never an access check.
 */
@Component
public class PracticeAddresses {

	private static final String WEB_NAME = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?";

	private final JdbcTemplate jdbc;
	private final String main;
	private final String pattern;

	public PracticeAddresses(JdbcTemplate jdbc,
			@Value("${app.frontend-url:${billing.frontend-url:http://localhost:5173}}") String main,
			@Value("${app.practice-url:}") String pattern) {
		this.jdbc = jdbc;
		this.main = main.trim().replaceAll("/+$", "");
		this.pattern = pattern.trim().replaceAll("/+$", "");
		if (!this.pattern.isEmpty() && !this.pattern.matches("https?://\\*\\.[^/*]+")) {
			throw new IllegalStateException("PRACTICE_URL must look like https://*.example.com");
		}
	}

	/** The practice's address, without a slash at the end. The main address when practice addresses are off. */
	public String of(UUID orgId) {
		if (pattern.isEmpty() || orgId == null) {
			return main;
		}
		List<String> slug = jdbc.queryForList("SELECT slug FROM organizations WHERE id = ?", String.class, orgId);
		return slug.isEmpty() || !slug.get(0).matches(WEB_NAME) ? main : pattern.replace("*", slug.get(0));
	}

	/** The address of the person's practice; the main address for platform staff. */
	public String ofUser(UUID userId) {
		List<UUID> org = pattern.isEmpty() ? List.of()
				: jdbc.queryForList("SELECT organization_id FROM memberships WHERE user_id = ? LIMIT 1", UUID.class, userId);
		return org.isEmpty() ? main : of(org.get(0));
	}

	/**
	 * Where an outside page (Stripe) sends the person back to: the practice's address, or the main address when they
	 * are working there now, because their sign-in belongs to the address they use.
	 */
	public String returnTo(UUID orgId) {
		if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a
				&& main.equalsIgnoreCase(a.getRequest().getHeader("Origin"))) {
			return main;
		}
		return of(orgId);
	}
}
