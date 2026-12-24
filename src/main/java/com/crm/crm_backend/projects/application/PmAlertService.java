package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.crm.crm_backend.projects.api.PmDtos.AlertView;
import com.crm.crm_backend.projects.api.PmDtos.AlertsView;
import com.crm.crm_backend.projects.domain.PmAlert;
import com.crm.crm_backend.projects.infrastructure.PmAlertRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

import jakarta.mail.internet.MimeMessage;

/**
 * Projects alerts: an in-app message under the bell and, when the practice allows it, an email.
 * A failed email is logged, never thrown. Nobody is alerted about their own action.
 */
@Service
public class PmAlertService {

	private static final Logger log = LoggerFactory.getLogger(PmAlertService.class);

	private final PmAlertRepository repo;
	private final PmSupport support;
	private final JavaMailSender mail;

	@Value("${app.mail.from:info@utessa.com}")
	private String mailFrom;

	@Autowired
	private PracticeAddresses addresses;

	public PmAlertService(PmAlertRepository repo, PmSupport support, @Autowired(required = false) JavaMailSender mail) {
		this.repo = repo;
		this.support = support;
		this.mail = mail;
	}

	public record Alert(String kind, String title, String body, String link, String refKey) {
	}

	/**
	 * Builds an alert that never includes patient labels. Pass the task when known so clinical / PATIENT-linked
	 * work stays PHI-safe in email and text too.
	 */
	public static Alert safeAlert(String kind, String title, String body, String link, String refKey,
			com.crm.crm_backend.projects.domain.PmTask task) {
		String safeTitle = PmSupport.clean(title, 255);
		String safeBody = PmSupport.clean(body, 2000);
		if (task != null && (task.isClinical() || task.isPatientLinked())) {
			// Titles and bodies from callers should already omit patient names; strip common label patterns just in case.
			safeBody = scrubPhi(safeBody);
			safeTitle = scrubPhi(safeTitle);
		}
		return new Alert(kind, safeTitle, safeBody, link, refKey);
	}

	private static String scrubPhi(String text) {
		if (text == null) {
			return null;
		}
		// Never ship "patient: Name" style fragments in outbound alerts.
		return text.replaceAll("(?i)patient\\s*[:=]\\s*[^.;\\n]+", "linked patient")
				.replaceAll("(?i)\\bMRN\\s*[:=]?\\s*\\S+", "record");
	}

	/** Alerts each person once (per refKey, when given), skipping {@code actor} and people who can't use Projects. */
	public void notify(UUID org, Collection<UUID> users, UUID actor, Alert a) {
		var settings = support.settings(org);
		boolean email = settings.isEmailAlerts();
		boolean text = settings.isTextAlerts();
		String base = email ? addresses.of(org) : null;
		for (UUID user : new LinkedHashSet<>(users)) {
			if (user == null || user.equals(actor) || !support.canUse(org, user)) {
				continue;
			}
			if (a.refKey() != null && repo.existsByOrganizationIdAndUserIdAndRefKey(org, user, a.refKey())) {
				continue;
			}
			PmAlert t = new PmAlert();
			t.setOrganizationId(org);
			t.setUserId(user);
			t.setKind(a.kind());
			t.setTitle(PmSupport.clean(a.title(), 255));
			t.setBody(PmSupport.clean(a.body(), 2000));
			t.setLink(a.link());
			t.setRefKey(a.refKey());
			repo.save(t);
			if (email) {
				support.email(user).ifPresent(addr -> afterCommit(() -> sendEmail(addr, a, base)));
			}
			if (text) {
				support.phone(user).ifPresent(phone -> afterCommit(() -> sendSms(phone, a)));
			}
		}
	}

	private void sendSms(String phone, Alert a) {
		// RingCentral outbound for Projects is practice-scoped and optional; in local/dev we log only.
		String body = (a.title() == null ? "" : a.title()) + (a.body() == null || a.body().isBlank() ? "" : " — " + a.body());
		body = PmSupport.clean(body, 300);
		log.info("[DEV] Projects SMS to {}: {}", phone, body);
	}

	private static void afterCommit(Runnable r) {
		if (TransactionSynchronizationManager.isSynchronizationActive()) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					r.run();
				}
			});
		} else {
			r.run();
		}
	}

	private void sendEmail(String to, Alert a, String base) {
		if (mail == null) {
			log.info("[DEV] Projects alert for {}: {}", to, a.title());
			return;
		}
		try {
			String link = a.link() == null ? base : base + a.link();
			MimeMessage message = mail.createMimeMessage();
			MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
			helper.setFrom(mailFrom, "Utessa Projects");
			helper.setTo(to);
			helper.setSubject(a.title());
			String body = a.body() == null ? "" : a.body();
			String html = """
					<!DOCTYPE html>
					<html><head><meta charset="utf-8"></head>
					<body style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #f7f8fb; padding: 30px; margin: 0;">
					  <div style="max-width: 480px; margin: 0 auto; background: #ffffff; border-radius: 5px; padding: 28px; border: 1px solid #e5e7eb;">
					    <h2 style="color: #0f172a; margin-top: 0; font-size: 18px;">%s</h2>
					    <p style="color: #475569; font-size: 14px; line-height: 1.5;">%s</p>
					    <p style="margin: 24px 0 0;"><a href="%s" style="background: #03767E; color: #ffffff; text-decoration: none; padding: 10px 20px; border-radius: 5px; font-weight: 600; display: inline-block;">Open the task</a></p>
					  </div>
					</body></html>
					""".formatted(HtmlUtils.htmlEscape(a.title()), HtmlUtils.htmlEscape(body), HtmlUtils.htmlEscape(link));
			helper.setText(a.title() + "\n\n" + body + "\n\n" + link, html);
			mail.send(message);
		} catch (Exception ex) {
			log.warn("Projects alert email to {} failed: {}", to, ex.getMessage());
		}
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public AlertsView list(UserPrincipal p) {
		support.require(p);
		UUID org = p.organizationId();
		List<AlertView> items = repo.findTop50ByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, p.userId()).stream()
				.map(a -> new AlertView(a.getId(), a.getKind(), a.getTitle(), a.getBody(), a.getLink(), a.getReadAt() != null, a.getCreatedAt()))
				.toList();
		return new AlertsView(repo.countByOrganizationIdAndUserIdAndReadAtIsNull(org, p.userId()), items);
	}

	@Transactional
	public AlertsView markRead(UserPrincipal p, UUID id) {
		support.require(p);
		PmAlert a = repo.findByIdAndOrganizationIdAndUserId(id, p.organizationId(), p.userId())
				.orElseThrow(() -> ApiException.notFound("Alert not found."));
		if (a.getReadAt() == null) {
			a.setReadAt(Instant.now());
			repo.save(a);
		}
		return list(p);
	}

	@Transactional
	public AlertsView markAllRead(UserPrincipal p) {
		support.require(p);
		Instant now = Instant.now();
		List<PmAlert> unread = repo.findByOrganizationIdAndUserIdAndReadAtIsNull(p.organizationId(), p.userId());
		unread.forEach(a -> a.setReadAt(now));
		repo.saveAll(unread);
		return list(p);
	}
}
