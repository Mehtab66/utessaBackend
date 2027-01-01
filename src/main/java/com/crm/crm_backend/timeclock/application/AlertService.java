package com.crm.crm_backend.timeclock.application;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.AlertView;
import com.crm.crm_backend.timeclock.api.dto.TcDtos.AlertsView;
import com.crm.crm_backend.timeclock.domain.TcAlert;
import com.crm.crm_backend.timeclock.infrastructure.TcAlertRepository;

import jakarta.mail.internet.MimeMessage;

/**
 * Time Clock alerts: an in-app message for each person (shown under the bell) and, when the practice
 * allows it, an email. A failed email is logged, never thrown.
 */
@Service
public class AlertService {

	private static final Logger log = LoggerFactory.getLogger(AlertService.class);

	private final TcAlertRepository repo;
	private final TcSupport support;
	private final JavaMailSender mail;

	@Value("${app.mail.from:info@utessa.com}")
	private String mailFrom;

	@Autowired
	private PracticeAddresses addresses;

	public AlertService(TcAlertRepository repo, TcSupport support, @Autowired(required = false) JavaMailSender mail) {
		this.repo = repo;
		this.support = support;
		this.mail = mail;
	}

	/* ── Sending ────────────────────────────────────────────────────── */

	public record Alert(String kind, String title, String body, String link, String refKey) {
		public Alert(String kind, String title, String body, String link) {
			this(kind, title, body, link, null);
		}
	}

	/** Alerts one person. With a refKey the same alert is never sent to them twice. */
	public void notify(UUID org, UUID user, Alert a) {
		notifyAll(org, List.of(user), a);
	}

	/** Alerts everyone who manages time, except {@code except} (usually the person who acted). */
	public void notifyManagers(UUID org, UUID except, Alert a) {
		Set<UUID> to = new LinkedHashSet<>(support.managers(org));
		if (except != null) {
			to.remove(except);
		}
		notifyAll(org, to, a);
	}

	public void notifyAll(UUID org, Collection<UUID> users, Alert a) {
		boolean email = support.settings(org).isEmailAlerts();
		String base = email ? addresses.of(org) : null;
		for (UUID user : new LinkedHashSet<>(users)) {
			if (a.refKey() != null && repo.existsByOrganizationIdAndUserIdAndRefKey(org, user, a.refKey())) {
				continue;
			}
			TcAlert t = new TcAlert();
			t.setOrganizationId(org);
			t.setUserId(user);
			t.setKind(a.kind());
			t.setTitle(TcSupport.clean(a.title(), 255));
			t.setBody(TcSupport.clean(a.body(), 2000));
			t.setLink(a.link());
			t.setRefKey(a.refKey());
			repo.save(t);
			if (email) {
				support.email(user).ifPresent(addr -> afterCommit(() -> CompletableFuture.runAsync(() -> sendEmail(addr, a, base))));
			}
		}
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
			log.info("[DEV] Time Clock alert for {}: {}", to, a.title());
			return;
		}
		try {
			String link = a.link() == null ? base : base + a.link();
			MimeMessage message = mail.createMimeMessage();
			MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
			helper.setFrom(mailFrom, "Utessa Time Clock");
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
					    <p style="margin: 24px 0 0;"><a href="%s" style="background: #03767E; color: #ffffff; text-decoration: none; padding: 10px 20px; border-radius: 5px; font-weight: 600; display: inline-block;">Open Time Clock</a></p>
					  </div>
					</body></html>
					""".formatted(HtmlUtils.htmlEscape(a.title()), HtmlUtils.htmlEscape(body), HtmlUtils.htmlEscape(link));
			helper.setText(a.title() + "\n\n" + body + "\n\n" + link, html);
			mail.send(message);
		} catch (Exception ex) {
			log.warn("Time Clock alert email to {} failed: {}", to, ex.getMessage());
		}
	}

	/* ── Reading ────────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public AlertsView list(UserPrincipal p) {
		support.requireUseOrAdmin(p);
		UUID org = support.org(p);
		List<AlertView> items = repo.findTop50ByOrganizationIdAndUserIdOrderByCreatedAtDesc(org, p.userId()).stream()
				.map(a -> new AlertView(a.getId(), a.getKind(), a.getTitle(), a.getBody(), a.getLink(), a.getReadAt() != null, a.getCreatedAt()))
				.toList();
		return new AlertsView(repo.countByOrganizationIdAndUserIdAndReadAtIsNull(org, p.userId()), items);
	}

	@Transactional
	public AlertsView markRead(UserPrincipal p, UUID id) {
		support.requireUseOrAdmin(p);
		TcAlert a = repo.findByIdAndOrganizationIdAndUserId(id, support.org(p), p.userId())
				.orElseThrow(() -> ApiException.notFound("Alert not found."));
		if (a.getReadAt() == null) {
			a.setReadAt(Instant.now());
			repo.save(a);
		}
		return list(p);
	}

	@Transactional
	public AlertsView markAllRead(UserPrincipal p) {
		support.requireUseOrAdmin(p);
		Instant now = Instant.now();
		List<TcAlert> unread = repo.findByOrganizationIdAndUserIdAndReadAtIsNull(support.org(p), p.userId());
		unread.forEach(a -> a.setReadAt(now));
		repo.saveAll(unread);
		return list(p);
	}
}
