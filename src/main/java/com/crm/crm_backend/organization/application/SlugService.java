package com.crm.crm_backend.organization.application;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;

/** The practice's short name. It is also the first part of its web address, so it follows the rules for web names. */
@Service
public class SlugService {

	/** The longest name one part of a web address may have. */
	static final int MAX_LENGTH = 63;

	/** Addresses Utessa needs for itself (or may need later); a practice with such a name gets a number, like "admin-1". */
	static final Set<String> RESERVED = Set.of(
			"www", "app", "api", "admin", "platform", "login", "signup", "auth", "account", "accounts",
			"mail", "email", "smtp", "imap", "pop", "ftp", "ns1", "ns2", "mx", "webmail", "autodiscover",
			"static", "assets", "cdn", "files", "media", "status", "help", "support", "docs", "blog",
			"billing", "pay", "payments", "security", "dev", "test", "staging", "demo", "sandbox", "localhost",
			"utessa");

	private final OrganizationRepository organizationRepository;

	public SlugService(OrganizationRepository organizationRepository) {
		this.organizationRepository = organizationRepository;
	}

	public String uniqueSlug(String name) {
		String base = Normalizer.normalize(name, Normalizer.Form.NFD)
				.replaceAll("\\p{M}", "")
				.toLowerCase(Locale.ROOT)
				.replaceAll("[^a-z0-9]+", "-")
				.replaceAll("(^-|-$)", "");
		if (base.isBlank()) {
			base = "org";
		}
		base = cut(base, MAX_LENGTH);
		String candidate = base;
		int i = 1;
		while (RESERVED.contains(candidate) || organizationRepository.existsBySlug(candidate)) {
			candidate = withSuffix(base, String.valueOf(i++));
			if (i > 50) {
				candidate = withSuffix(base, UUID.randomUUID().toString().substring(0, 8));
				break;
			}
		}
		return candidate;
	}

	private static String withSuffix(String base, String suffix) {
		return cut(base, MAX_LENGTH - suffix.length() - 1) + "-" + suffix;
	}

	/** Shortens a name without leaving a dash at the end. */
	private static String cut(String s, int max) {
		return s.length() <= max ? s : s.substring(0, max).replaceAll("-+$", "");
	}
}
