package com.crm.crm_backend.crm.application;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormAnswers;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormSent;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormSettings;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormSettingsBody;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormTicket;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.FormView;
import com.crm.crm_backend.crm.api.dto.OutsideDtos.WebReferral;
import com.crm.crm_backend.crm.domain.Fax;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.infrastructure.FaxRepository;
import com.crm.crm_backend.identity.application.PasswordResetService;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The practice's referral form for offices without Utessa. The sender first confirms their email with a code. What
 * they send lands in the Faxes inbox like a fax: a person checks it before a patient or referral is created.
 */
@Service
public class WebFormService {

	private static final int MAX_FILES = 5;
	private static final Duration TICKET_LIFE = Duration.ofHours(2);
	private static final String TRY_LATER = "Too many tries. Please wait an hour, or call the practice.";

	private record Form(UUID org, boolean enabled, String intro) {
	}

	private final JdbcTemplate jdbc;
	private final ReferralLinks links;
	private final PracticeLetterhead letterheads;
	private final OrganizationRepository organizations;
	private final EntitlementService entitlements;
	private final FileGuard guard;
	private final ReferralPdf pdf;
	private final FaxRepository faxes;
	private final TaskService tasks;
	private final CrmSupport support;
	private final AccessLog access;
	private final ObjectMapper json;
	private final TransactionTemplate tx;

	public WebFormService(JdbcTemplate jdbc, ReferralLinks links, PracticeLetterhead letterheads, OrganizationRepository organizations,
			EntitlementService entitlements, FileGuard guard, ReferralPdf pdf, FaxRepository faxes, TaskService tasks, CrmSupport support,
			AccessLog access, ObjectMapper json, PlatformTransactionManager tm) {
		this.jdbc = jdbc;
		this.links = links;
		this.letterheads = letterheads;
		this.organizations = organizations;
		this.entitlements = entitlements;
		this.guard = guard;
		this.pdf = pdf;
		this.faxes = faxes;
		this.tasks = tasks;
		this.support = support;
		this.access = access;
		this.json = json;
		this.tx = new TransactionTemplate(tm);
	}

	// ── the practice ────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public FormSettings settings(UserPrincipal principal) {
		support.requireAdmin(principal);
		UUID org = support.orgId();
		return jdbc.query("SELECT enabled, intro, slug FROM crm_referral_forms WHERE organization_id = ?",
				(rs, i) -> settings(rs.getBoolean(1), rs.getString(2), rs.getString(3)), org).stream().findFirst()
				.orElseGet(() -> settings(false, null, slug(org)));
	}

	@Transactional
	public FormSettings save(UserPrincipal principal, FormSettingsBody body) {
		support.requireAdmin(principal);
		if (body.enabled()) {
			links.requireReady();
		}
		UUID org = support.orgId();
		jdbc.update("INSERT INTO crm_referral_forms (organization_id, slug, enabled, intro) VALUES (?, ?, ?, ?) ON CONFLICT (organization_id) "
				+ "DO UPDATE SET enabled = EXCLUDED.enabled, intro = EXCLUDED.intro, updated_at = NOW()", org, slug(org), body.enabled(),
				CrmSupport.clean(body.intro()));
		return settings(principal);
	}

	/** What the sender typed, so staff don't type it again. */
	@Transactional(readOnly = true)
	public FormAnswers answers(UserPrincipal principal, UUID faxId) {
		support.require(principal, "referrals");
		Fax f = faxes.findByIdAndOrganizationId(faxId, support.orgId()).filter(x -> x.getFormData() != null)
				.orElseThrow(() -> ApiException.notFound("Form not found."));
		try {
			String email = jdbc.queryForList("SELECT email FROM crm_referral_links WHERE organization_id = ? AND fax_id = ? LIMIT 1", String.class,
					support.orgId(), faxId).stream().findFirst().orElse(null);
			return new FormAnswers(email, json.readValue(f.getFormData(), WebReferral.class));
		} catch (IOException ex) {
			throw ApiException.conflict("This form could not be read. Use the pages beside it.");
		}
	}

	private FormSettings settings(boolean enabled, String intro, String slug) {
		return new FormSettings(enabled, intro, links.formAddress(slug), links.problem(), links.warning());
	}

	private String slug(UUID org) {
		return organizations.findById(org).map(o -> o.getSlug()).orElseThrow(() -> ApiException.notFound("Practice not found."));
	}

	// ── the sender ──────────────────────────────────────────────────────

	public FormView view(String slug) {
		Form f = form(slug);
		var p = letterheads.of(f.org());
		return new FormView(p.name(), p.phone(), p.fax(), f.intro());
	}

	public void sendCode(String slug, String rawEmail, String ip) {
		Form f = form(slug);
		String email = rawEmail.trim().toLowerCase(Locale.ROOT);
		links.limit("form-ip", String.valueOf(ip), 15, Duration.ofHours(1), TRY_LATER);
		links.limit("form-code-gap", f.org() + email, 1, Duration.ofSeconds(20), "A code was just sent. Please wait a moment before you ask for another.");
		links.limit("form-email", email, 6, Duration.ofHours(1), TRY_LATER);
		links.limit("form-org", f.org().toString(), 200, Duration.ofHours(1), TRY_LATER);
		String code = ReferralLinks.code();
		tx.executeWithoutResult(s -> {
			jdbc.update("DELETE FROM crm_form_checks WHERE created_at < NOW() - INTERVAL '2 days'");
			jdbc.update("UPDATE crm_form_checks SET expires_at = NOW() WHERE organization_id = ? AND email = ? AND used_at IS NULL", f.org(), email);
			UUID id = UUID.randomUUID();
			jdbc.update("INSERT INTO crm_form_checks (id, organization_id, email, code_hash, expires_at) VALUES (?, ?, ?, ?, ?)", id, f.org(), email,
					ReferralLinks.codeHash(code, id), ReferralLinks.in(ReferralLinks.CODE_LIFE));
			links.mailCode(f.org(), email, code);
		});
	}

	/** The right code gives a ticket; only the ticket can send. */
	public FormTicket check(String slug, String rawEmail, String code) {
		Form f = form(slug);
		String email = rawEmail.trim().toLowerCase(Locale.ROOT);
		record Row(UUID id, String hash, int wrong) {
		}
		String ticket = tx.execute(s -> {
			Row row = jdbc.query("SELECT id, code_hash, wrong FROM crm_form_checks WHERE organization_id = ? AND email = ? AND used_at IS NULL "
					+ "AND expires_at > NOW() ORDER BY created_at DESC LIMIT 1 FOR UPDATE",
					(rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3)), f.org(), email).stream().findFirst().orElse(null);
			if (row == null || row.wrong() >= ReferralLinks.MAX_WRONG_PER_CODE) {
				return null;
			}
			if (!ReferralLinks.same(row.hash(), ReferralLinks.codeHash(code.replaceAll("\\s", ""), row.id()))) {
				jdbc.update("UPDATE crm_form_checks SET wrong = wrong + 1 WHERE id = ?", row.id());
				return null;
			}
			String t = ReferralLinks.secret();
			jdbc.update("UPDATE crm_form_checks SET used_at = NOW(), ticket_hash = ?, expires_at = ? WHERE id = ?", PasswordResetService.hash(t),
					ReferralLinks.in(TICKET_LIFE), row.id());
			return t;
		});
		if (ticket == null) {
			throw ApiException.badRequest("Wrong or expired code. Check the email, or ask for a new code.");
		}
		return new FormTicket(ticket);
	}

	public FormSent send(String slug, String ticket, WebReferral w, List<MultipartFile> files) {
		Form f = form(slug);
		String email = ticket == null || ticket.length() > 200 ? null : jdbc.queryForList("SELECT email FROM crm_form_checks WHERE organization_id = ? "
				+ "AND ticket_hash = ? AND expires_at > NOW()", String.class, f.org(), PasswordResetService.hash(ticket)).stream().findFirst().orElse(null);
		if (email == null) {
			throw ApiException.unauthorized("Please confirm your email again. Your answers are kept on this page.");
		}
		phone(w.patientPhone(), "the patient's phone");
		phone(w.officePhone(), "your office phone");
		if (CrmSupport.clean(w.officeFax()) != null) {
			phone(w.officeFax(), "your office fax");
		}
		if (w.patientDateOfBirth().isAfter(LocalDate.now()) || w.patientDateOfBirth().isBefore(LocalDate.now().minusYears(130))) {
			throw ApiException.badRequest("Check the patient's date of birth.");
		}
		List<MultipartFile> given = files == null ? List.of() : files.stream().filter(x -> !x.isEmpty()).toList();
		if (given.size() > MAX_FILES) {
			throw ApiException.badRequest("You can add up to " + MAX_FILES + " files.");
		}
		links.limit("form-send", f.org() + email, 20, Duration.ofHours(1), TRY_LATER);
		List<byte[]> clean = new ArrayList<>();
		for (MultipartFile file : given) {
			try {
				clean.add(guard.fromOutside(OutsideReferralService.bytes(file)));
			} catch (ApiException ex) {
				throw new ApiException(ex.getStatus(), OutsideReferralService.pdfName(file.getOriginalFilename()).replaceAll("\\.pdf$", "") + ": " + ex.getMessage());
			}
		}
		String practice = letterheads.of(f.org()).name();
		byte[] pages = pdf.webForm(practice, email, w, clean);
		TenantContext.set(f.org(), null, null);
		try {
			Fax saved = tx.execute(s -> {
				Fax in = new Fax();
				in.setDirection("IN");
				in.setStatus("RECEIVED");
				in.setSource("WEB_FORM");
				in.setPartyName(CrmSupport.truncate(w.officeName().trim(), 150));
				in.setFaxNumber(CrmSupport.clean(w.officeFax()));
				in.setReceivedAt(Instant.now());
				in.setDocumentType("Referral");
				in.setCreatedByName("Web form");
				in.setFileName("web-form.pdf");
				in.setContentType("application/pdf");
				in.setFileData(pages);
				in.setFileSize(pages.length);
				in.setPages(pdf.pages(pages));
				in.setFormData(bytes(w));
				Fax kept = faxes.saveAndFlush(in);
				var link = links.forForm(f.org(), kept.getId(), email, CrmSupport.truncate(w.officeName().trim(), 255));
				if (w.urgent()) {
					tasks.createSystemTask(null, null, null, null, "Urgent referral from " + in.getPartyName() + " is waiting in Faxes", "FOLLOW_UP",
							Priority.URGENT, Instant.now(), null);
				}
				links.mailLater(link, practice + " received your referral", "Thank you. You can follow the status, add documents and write to the practice with this link.",
						"See the status");
				return kept;
			});
			access.writeOutside(f.org(), CrmSupport.truncate(w.referringProviderName().trim() + " (" + w.officeName().trim() + ")", 150), "CREATE", "FAX", saved.getId(),
					null, null, "Sent a referral with the web form");
			return new FormSent(reference(saved.getId()), practice);
		} finally {
			TenantContext.clear();
		}
	}

	static String reference(UUID id) {
		return id.toString().substring(0, 8).toUpperCase(Locale.ROOT);
	}

	/** The same answer for a form that is off, that never existed, or whose practice has no plan. */
	private Form form(String slug) {
		Form f = slug == null || slug.length() > 90 ? null : jdbc.query("SELECT organization_id, enabled, intro FROM crm_referral_forms WHERE slug = ?",
				(rs, i) -> new Form(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getString(3)), slug).stream().findFirst().orElse(null);
		if (f == null || !f.enabled() || links.problem() != null || !entitlements.forOrganization(f.org()).allows(BillingModule.CRM)) {
			throw ApiException.notFound("This referral form is not available. Please call the practice.");
		}
		return f;
	}

	private byte[] bytes(WebReferral w) {
		try {
			return json.writeValueAsBytes(w);
		} catch (IOException ex) {
			throw new IllegalStateException("Could not save the form", ex);
		}
	}

	private static void phone(String value, String what) {
		String n = CrmSupport.normalizePhone(value);
		if (n == null || n.length() != 10) {
			throw ApiException.badRequest("Check " + what + ": it needs 10 digits.");
		}
	}
}
