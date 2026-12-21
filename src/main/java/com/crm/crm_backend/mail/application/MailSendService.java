package com.crm.crm_backend.mail.application;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleTokens;
import com.crm.crm_backend.calendar.application.MicrosoftClient;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.application.MicrosoftTokens;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.crm.application.CrmSupport;
import com.crm.crm_backend.crm.domain.Activity;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.infrastructure.ActivityRepository;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.mail.application.MailAttachmentService.FileData;
import com.crm.crm_backend.mail.domain.MailMailbox;
import com.crm.crm_backend.mail.domain.MailMessage;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.mail.infrastructure.MailMessageRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.activation.DataHandler;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;

/**
 * Inbox phase 2: send a new email, reply, reply all or forward, from the person's own Gmail or Outlook, with
 * attachments. The email goes out from their own address and lands in their own Sent folder; the next sync copies
 * it into Utessa and links it (patients get an "Email sent" timeline entry).
 *
 * <p>Patients: never emailed when marked do not contact; without email consent on file only when the person ticks
 * that the patient agreed (logged on the patient's timeline).</p>
 */
@Service
public class MailSendService {

	private static final Logger log = LoggerFactory.getLogger(MailSendService.class);
	public static final String NEW = "NEW";
	public static final String REPLY = "REPLY";
	public static final String REPLY_ALL = "REPLY_ALL";
	public static final String FORWARD = "FORWARD";
	static final long MAX_TOTAL_GOOGLE = 10L * 1024 * 1024;
	/** Graph takes attachments up to 3 MB in one request. */
	static final long MAX_TOTAL_MICROSOFT = 3L * 1024 * 1024;
	static final int MAX_RECIPIENTS = 50;
	private static final ObjectMapper JSON = new ObjectMapper();

	private final MailMailboxRepository mailboxes;
	private final MailMessageRepository messages;
	private final CalConnectionRepository connections;
	private final GoogleTokens google;
	private final MicrosoftTokens microsoft;
	private final MailSyncService sync;
	private final MailAttachmentService attachments;
	private final NamedParameterJdbcTemplate jdbc;
	private final ActivityRepository activities;
	private final UserRepository users;

	private final MailAccess access;

	public MailSendService(MailMailboxRepository mailboxes, MailMessageRepository messages,
			CalConnectionRepository connections, GoogleTokens google, MicrosoftTokens microsoft, MailSyncService sync,
			MailAttachmentService attachments, NamedParameterJdbcTemplate jdbc, ActivityRepository activities,
			UserRepository users, MailAccess access) {
		this.access = access;
		this.mailboxes = mailboxes;
		this.messages = messages;
		this.connections = connections;
		this.google = google;
		this.microsoft = microsoft;
		this.sync = sync;
		this.attachments = attachments;
		this.jdbc = jdbc;
		this.activities = activities;
		this.users = users;
	}

	/** True when the connection may send mail. */
	public static boolean canSend(CalConnection c) {
		if (!MailSyncService.hasMail(c)) {
			return false;
		}
		return CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())
				? c.getScopes().contains(GoogleClient.SCOPE_GMAIL_SEND)
				: MicrosoftClient.hasSend(c.getScopes());
	}

	public record Draft(String mode, UUID mailboxId, UUID replyToId, List<String> to, List<String> cc, String subject,
			String body, boolean patientAgreed) {
	}

	/** A patient among the recipients, for the warning before sending. */
	public record PatientRecipient(UUID id, String name, String email, boolean consentEmail, boolean doNotContact) {
	}

	public record Sent(String mailbox, int recipients) {
	}

	/** Patients (leads and patients) whose email is one of these addresses. */
	public List<PatientRecipient> patientsAmong(UUID orgId, Set<String> emails) {
		if (emails.isEmpty()) {
			return List.of();
		}
		return jdbc.query("""
				select id, full_name, lower(trim(email)) as email, consent_email, do_not_contact from crm_patients
				where organization_id = :org and email is not null and lower(trim(email)) in (:emails) order by full_name
				""", new MapSqlParameterSource().addValue("org", orgId).addValue("emails", emails),
				(rs, i) -> new PatientRecipient(rs.getObject("id", UUID.class), rs.getString("full_name"), rs.getString("email"),
						rs.getBoolean("consent_email"), rs.getBoolean("do_not_contact")));
	}

	public Sent send(UserPrincipal p, Draft d, List<FileData> files) {
		RoleGuard.requireOrgAccess(p, MailService.PERM);
		String mode = d.mode() == null ? NEW : d.mode().toUpperCase(Locale.ROOT);
		if (!List.of(NEW, REPLY, REPLY_ALL, FORWARD).contains(mode)) {
			throw ApiException.badRequest("Unknown send mode.");
		}
		MailMessage original = null;
		MailMailbox box;
		if (NEW.equals(mode)) {
			if (d.mailboxId() != null) {
				box = access.box(p, d.mailboxId());
			} else {
				// A mailbox is made on first use; sending may come before the first sync.
				connections.findByOrganizationIdAndUserId(p.organizationId(), p.userId()).forEach(sync::ensureMailbox);
				List<MailMailbox> boxes = mailboxes.findByOrganizationIdAndUserIdOrderByProviderAsc(p.organizationId(), p.userId());
				if (boxes.isEmpty()) {
					throw ApiException.conflict("Connect your email first.");
				}
				// The first one that can send; otherwise the first one, so the "Allow sending" message below applies.
				box = boxes.stream().filter(b -> canSend(connections.findById(b.getConnectionId()).orElse(null))).findFirst()
						.orElse(boxes.get(0));
			}
		} else {
			if (d.replyToId() == null) {
				throw ApiException.badRequest("Choose the email to answer.");
			}
			original = access.message(p, d.replyToId());
			UUID boxId = original.getMailboxId();
			box = mailboxes.findById(boxId).orElseThrow(() -> ApiException.notFound("Mailbox not found."));
		}
		CalConnection c = connections.findById(box.getConnectionId()).orElse(null);
		if (c == null || !c.isConnected()) {
			throw ApiException.conflict(box.isTeam() ? "This team mailbox needs to be connected again by an owner or admin."
					: "Your email account needs to be connected again.");
		}
		if (!canSend(c)) {
			throw ApiException.conflict("Utessa can't send from this mailbox yet. Choose \"Allow sending\" in the Inbox and accept on "
					+ (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider()) ? "Google's" : "Microsoft's") + " screen.");
		}

		List<String> to = addresses(d.to(), "To");
		List<String> cc = addresses(d.cc(), "Cc");
		if (to.isEmpty()) {
			throw ApiException.badRequest("Add at least one recipient.");
		}
		if (to.size() + cc.size() > MAX_RECIPIENTS) {
			throw ApiException.badRequest("Send to at most " + MAX_RECIPIENTS + " people at once.");
		}
		String subject = CrmSupport.truncate(d.subject() == null ? "" : d.subject().replaceAll("[\\r\\n]+", " ").trim(), 500);
		String body = d.body() == null ? "" : d.body();
		if (body.length() > 200_000) {
			throw ApiException.badRequest("The message is too long.");
		}
		if (subject.isBlank() && body.isBlank() && files.isEmpty()) {
			throw ApiException.badRequest("Write a message first.");
		}

		// Patients: do not contact blocks; no email consent needs the person's confirmation.
		Set<String> all = new LinkedHashSet<>(to);
		all.addAll(cc);
		List<PatientRecipient> pats = patientsAmong(p.organizationId(), all);
		for (PatientRecipient pr : pats) {
			if (pr.doNotContact()) {
				throw ApiException.badRequest(pr.name() + " is marked do not contact. Remove " + pr.email() + " to send.");
			}
		}
		List<PatientRecipient> noConsent = pats.stream().filter(x -> !x.consentEmail()).toList();
		if (!noConsent.isEmpty() && !d.patientAgreed()) {
			throw ApiException.badRequest(String.join(", ", noConsent.stream().map(PatientRecipient::name).toList())
					+ " has no email consent on file. Tick \"The patient agreed to get email\" if they did, or remove them.");
		}

		long total = files.stream().mapToLong(f -> f.data().length).sum();
		long max = CalConnection.PROVIDER_GOOGLE.equals(c.getProvider()) ? MAX_TOTAL_GOOGLE : MAX_TOTAL_MICROSOFT;
		if (total > max) {
			throw ApiException.badRequest("Attachments can be up to " + (max / (1024 * 1024)) + " MB in total for "
					+ (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider()) ? "Gmail" : "Outlook") + ".");
		}

		try {
			if (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
				sendGmail(c, mode, original, to, cc, subject, body, files, max - total);
			} else {
				sendOutlook(c, mode, original, to, cc, subject, body, files);
			}
		} catch (GoogleApiException ex) {
			throw ApiException.conflict("Gmail did not send the email: " + ex.getMessage());
		} catch (MicrosoftApiException ex) {
			throw ApiException.conflict("Outlook did not send the email: " + ex.getMessage());
		}

		String actor = users.findById(p.userId()).map(u -> u.getFullName()).orElse(p.email());
		for (PatientRecipient pr : noConsent) {
			Activity a = new Activity();
			a.setOrganizationId(p.organizationId());
			a.setActivityType(ActivityType.NOTE);
			a.setPatientId(pr.id());
			a.setSubject("Emailed without consent on file");
			a.setBody(actor + " confirmed the patient agreed to get email before sending \""
					+ (subject.isBlank() ? "(no subject)" : subject) + "\".");
			a.setActorUserId(p.userId());
			a.setActorName(CrmSupport.truncate(actor, 255));
			activities.save(a);
		}
		// Team mailbox: whoever answers an email nobody has taken becomes its owner.
		if (original != null && box.isTeam() && original.getAssignedUserId() == null && !FORWARD.equals(mode)) {
			original.setAssignedUserId(p.userId());
			original.setAssignedAt(java.time.Instant.now());
			messages.save(original);
		}
		// Copy it into Sent and link it now (best effort; the regular sync catches up otherwise).
		try {
			sync.sync(box.getId());
		} catch (RuntimeException ex) {
			log.warn("Mail sync after sending failed: {}", ex.toString());
		}
		return new Sent(box.getAccountEmail(), to.size() + cc.size());
	}

	// ── Gmail ────────────────────────────────────────────────────────────

	private void sendGmail(CalConnection c, String mode, MailMessage original, List<String> to, List<String> cc,
			String subject, String body, List<FileData> files, long roomLeft) {
		List<FileData> all = new ArrayList<>(files);
		String inReplyTo = null;
		String references = null;
		if (original != null) {
			JsonNode meta = google.gmailGet(c.getId(), "/users/me/messages/" + GoogleClient.enc(original.getProviderMessageId())
					+ "?format=metadata&metadataHeaders=Message-ID&metadataHeaders=References");
			for (JsonNode h : meta.path("payload").path("headers")) {
				String name = h.path("name").asText("");
				if (name.equalsIgnoreCase("Message-ID")) {
					inReplyTo = h.path("value").asText(null);
				} else if (name.equalsIgnoreCase("References")) {
					references = h.path("value").asText(null);
				}
			}
			if (FORWARD.equals(mode)) {
				// A forward carries the original attachments.
				long size = 0;
				for (MailAttachmentService.AttachmentInfo info : attachments.list(c, original)) {
					FileData f = attachments.fetch(c, original, info.key());
					size += f.data().length;
					if (size > roomLeft) {
						throw ApiException.badRequest("The original attachments are too large to forward from Utessa (10 MB in total).");
					}
					all.add(f);
				}
			}
		}
		byte[] raw;
		try {
			MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
			if (c.getAccountEmail() != null) {
				mime.setFrom(new InternetAddress(c.getAccountEmail(), c.getAccountName(), "UTF-8"));
			}
			mime.setRecipients(Message.RecipientType.TO, String.join(", ", to));
			if (!cc.isEmpty()) {
				mime.setRecipients(Message.RecipientType.CC, String.join(", ", cc));
			}
			mime.setSubject(subject, "UTF-8");
			if (inReplyTo != null && !FORWARD.equals(mode)) {
				mime.setHeader("In-Reply-To", inReplyTo);
				mime.setHeader("References", references == null || references.isBlank() ? inReplyTo : references + " " + inReplyTo);
			}
			if (all.isEmpty()) {
				mime.setText(body, "UTF-8");
			} else {
				MimeMultipart mixed = new MimeMultipart("mixed");
				MimeBodyPart text = new MimeBodyPart();
				text.setText(body, "UTF-8");
				mixed.addBodyPart(text);
				for (FileData f : all) {
					MimeBodyPart part = new MimeBodyPart();
					part.setDataHandler(new DataHandler(new ByteArrayDataSource(f.data(), f.contentType())));
					part.setFileName(jakarta.mail.internet.MimeUtility.encodeText(f.name(), "UTF-8", null));
					part.setDisposition(MimeBodyPart.ATTACHMENT);
					mixed.addBodyPart(part);
				}
				mime.setContent(mixed);
			}
			mime.saveChanges();
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			mime.writeTo(out);
			raw = out.toByteArray();
		} catch (Exception ex) {
			throw ApiException.badRequest("The email could not be prepared: " + ex.getMessage());
		}
		ObjectNode req = JSON.createObjectNode();
		req.put("raw", Base64.getUrlEncoder().withoutPadding().encodeToString(raw));
		if (original != null && original.getThreadId() != null && !FORWARD.equals(mode)) {
			req.put("threadId", original.getThreadId());
		}
		google.gmailPost(c.getId(), "/users/me/messages/send", req);
	}

	// ── Outlook ──────────────────────────────────────────────────────────

	private void sendOutlook(CalConnection c, String mode, MailMessage original, List<String> to, List<String> cc,
			String subject, String body, List<FileData> files) {
		if (original == null) {
			ObjectNode msg = outlookMessage(to, cc, subject, body);
			if (!files.isEmpty()) {
				ArrayNode list = msg.putArray("attachments");
				files.forEach(f -> list.add(outlookAttachment(f)));
			}
			ObjectNode req = JSON.createObjectNode();
			req.set("message", msg);
			req.put("saveToSentItems", true);
			microsoft.send(c.getId(), "POST", "/me/sendMail", req);
			return;
		}
		// Reply / reply all / forward: a draft from Outlook (keeps the conversation and, for a forward, the original
		// attachments), then our text and recipients, then send.
		String action = switch (mode) {
			case REPLY_ALL -> "createReplyAll";
			case FORWARD -> "createForward";
			default -> "createReply";
		};
		JsonNode draft = microsoft.send(c.getId(), "POST", "/me/messages/" + enc(original.getProviderMessageId()) + "/" + action,
				JSON.createObjectNode());
		String draftId = draft.path("id").asText(null);
		if (draftId == null || draftId.isBlank()) {
			throw new MicrosoftApiException(0, "Outlook did not make a draft.", "no_draft");
		}
		String path = "/me/messages/" + enc(draftId);
		try {
			microsoft.send(c.getId(), "PATCH", path, outlookMessage(to, cc, subject, body));
			for (FileData f : files) {
				microsoft.send(c.getId(), "POST", path + "/attachments", outlookAttachment(f));
			}
			microsoft.send(c.getId(), "POST", path + "/send", null);
		} catch (RuntimeException ex) {
			try {
				microsoft.send(c.getId(), "DELETE", path, null);
			} catch (RuntimeException ignored) {
				// The draft stays in the person's Drafts folder.
			}
			throw ex;
		}
	}

	private static ObjectNode outlookMessage(List<String> to, List<String> cc, String subject, String body) {
		ObjectNode msg = JSON.createObjectNode();
		msg.put("subject", subject);
		ObjectNode b = msg.putObject("body");
		b.put("contentType", "Text");
		b.put("content", body);
		ArrayNode toList = msg.putArray("toRecipients");
		to.forEach(e -> toList.addObject().putObject("emailAddress").put("address", e));
		ArrayNode ccList = msg.putArray("ccRecipients");
		cc.forEach(e -> ccList.addObject().putObject("emailAddress").put("address", e));
		return msg;
	}

	private static ObjectNode outlookAttachment(FileData f) {
		ObjectNode a = JSON.createObjectNode();
		a.put("@odata.type", "#microsoft.graph.fileAttachment");
		a.put("name", f.name());
		a.put("contentType", f.contentType());
		a.put("contentBytes", Base64.getEncoder().encodeToString(f.data()));
		return a;
	}

	// ── helpers ──────────────────────────────────────────────────────────

	/** Valid, lower-case, distinct addresses. A bad one is refused with its field name. */
	static List<String> addresses(List<String> in, String field) {
		Set<String> out = new LinkedHashSet<>();
		if (in != null) {
			for (String raw : in) {
				if (raw == null || raw.isBlank()) {
					continue;
				}
				for (MailAddresses.Address a : MailAddresses.parse(raw)) {
					try {
						new InternetAddress(a.email(), true);
					} catch (AddressException ex) {
						throw ApiException.badRequest(field + ": \"" + a.email() + "\" is not a valid email address.");
					}
					out.add(a.email());
				}
				if (MailAddresses.parse(raw).isEmpty()) {
					throw ApiException.badRequest(field + ": \"" + raw.trim() + "\" is not a valid email address.");
				}
			}
		}
		return new ArrayList<>(out);
	}

	static String enc(String v) {
		return GoogleClient.enc(v).replace("+", "%20");
	}

}
