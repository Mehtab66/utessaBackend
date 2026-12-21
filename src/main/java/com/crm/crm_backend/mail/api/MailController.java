package com.crm.crm_backend.mail.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.multipart.MultipartFile;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.mail.api.MailDtos.InboxStatus;
import com.crm.crm_backend.mail.api.MailDtos.LinkRequest;
import com.crm.crm_backend.mail.api.MailDtos.MessageDetail;
import com.crm.crm_backend.mail.api.MailDtos.MessagePage;
import com.crm.crm_backend.mail.api.MailDtos.MessageSummary;
import com.crm.crm_backend.mail.api.MailDtos.ReadRequest;
import com.crm.crm_backend.mail.api.MailDtos.RecordOption;
import com.crm.crm_backend.mail.api.MailDtos.SyncResponse;
import com.crm.crm_backend.mail.api.MailDtos.AttachmentView;
import com.crm.crm_backend.mail.api.MailDtos.PatientRecipientView;
import com.crm.crm_backend.mail.api.MailDtos.RecipientsRequest;
import com.crm.crm_backend.mail.api.MailDtos.SendRequest;
import com.crm.crm_backend.mail.api.MailDtos.SendResponse;
import com.crm.crm_backend.mail.application.MailAddresses;
import com.crm.crm_backend.mail.application.MailAttachmentService;
import com.crm.crm_backend.mail.application.MailAttachmentService.FileData;
import com.crm.crm_backend.mail.application.MailSendService;
import com.crm.crm_backend.mail.application.MailService;
import com.crm.crm_backend.mail.application.MailTeamService;
import com.crm.crm_backend.operations.api.dto.OpsDtos;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Inbox phase 1: the signed-in person's own Gmail / Outlook mail, read-only, linked to records. The sign-in popup
 * returns through the existing Google and Microsoft calendar callbacks.
 */
@RestController
@RequestMapping("/api/v1/mail")
public class MailController {

	private final MailService mail;
	private final MailSendService sender;
	private final MailAttachmentService attachments;
	private final MailTeamService team;

	public MailController(MailService mail, MailSendService sender, MailAttachmentService attachments, MailTeamService team) {
		this.team = team;
		this.mail = mail;
		this.sender = sender;
		this.attachments = attachments;
	}

	@GetMapping("/status")
	public InboxStatus status(@AuthenticationPrincipal UserPrincipal p) {
		return mail.status(p);
	}

	/** {@code provider}: GOOGLE or MICROSOFT. */
	@GetMapping("/connect-url")
	public AuthorizeResponse connectUrl(@AuthenticationPrincipal UserPrincipal p, @RequestParam String provider) {
		return mail.connectUrl(p, provider);
	}

	@PostMapping("/sync")
	public SyncResponse sync(@AuthenticationPrincipal UserPrincipal p) {
		return mail.syncNow(p);
	}

	@GetMapping("/messages")
	public MessagePage list(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam(defaultValue = "INBOX") String folder, @RequestParam(required = false) String q,
			@RequestParam(defaultValue = "false") boolean unread, @RequestParam(required = false) Boolean linked,
			@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
			@RequestParam(required = false) UUID mailbox, @RequestParam(required = false) String status,
			@RequestParam(required = false) String assigned) {
		return mail.list(p, folder, q, unread, linked, page, size, mailbox, status, assigned);
	}

	/** Unread and assigned counts for the top bar and the dashboard. */
	@GetMapping("/counts")
	public MailDtos.InboxCounts counts(@AuthenticationPrincipal UserPrincipal p) {
		return mail.counts(p);
	}

	@PostMapping("/messages/{id}/assign")
	public MessageDetail assign(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody MailDtos.AssignRequest r) {
		return mail.assign(p, id, r == null ? null : r.userId());
	}

	@PostMapping("/messages/{id}/done")
	public MessageDetail done(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody MailDtos.DoneRequest r) {
		return mail.done(p, id, r != null && r.done());
	}

	// ── team mailboxes (owners and admins) ───────────────────────────────

	@GetMapping("/team")
	public MailDtos.TeamAdminView teamList(@AuthenticationPrincipal UserPrincipal p) {
		return team.list(p);
	}

	@GetMapping("/team/connect-url")
	public com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse teamConnectUrl(
			@AuthenticationPrincipal UserPrincipal p, @RequestParam String provider) {
		return team.connectUrl(p, provider);
	}

	@PutMapping("/team/{id}")
	public MailDtos.TeamMailboxView teamUpdate(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody MailDtos.TeamMailboxRequest r) {
		return team.update(p, id, r);
	}

	@DeleteMapping("/team/{id}")
	public org.springframework.http.ResponseEntity<Void> teamRemove(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		team.remove(p, id);
		return org.springframework.http.ResponseEntity.noContent().build();
	}

	@GetMapping("/messages/{id}")
	public MessageDetail open(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return mail.open(p, id);
	}

	@PostMapping("/messages/{id}/read")
	public MessageSummary markRead(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody ReadRequest r) {
		return mail.markRead(p, id, r.read());
	}

	@PutMapping("/messages/{id}/link")
	public MessageDetail link(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestBody LinkRequest r) {
		return mail.link(p, id, r);
	}

	@GetMapping("/records")
	public List<RecordOption> records(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) String q,
			@RequestParam(required = false) List<String> types) {
		return mail.records(p, q, types);
	}

	// ── phase 2: send and attachments ─────────────────────────────────────

	/** A new email, reply, reply all or forward. {@code message} is JSON; {@code files} are attachments. */
	@PostMapping(value = "/send", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public SendResponse send(@AuthenticationPrincipal UserPrincipal p, @RequestPart("message") SendRequest r,
			@RequestPart(name = "files", required = false) List<MultipartFile> files) {
		List<FileData> data = new ArrayList<>();
		if (files != null) {
			for (MultipartFile f : files) {
				if (f == null || f.isEmpty()) {
					continue;
				}
				try {
					data.add(new FileData(f.getOriginalFilename() == null ? "attachment" : f.getOriginalFilename(),
							f.getContentType() == null ? "application/octet-stream" : f.getContentType(), f.getBytes()));
				} catch (IOException ex) {
					throw ApiException.badRequest("An attachment could not be read.");
				}
			}
		}
		MailSendService.Sent s = sender.send(p, new MailSendService.Draft(r.mode(), r.mailboxId(), r.replyToId(), r.to(),
				r.cc(), r.subject(), r.body(), r.patientAgreed()), data);
		return new SendResponse(s.mailbox(), s.recipients());
	}

	/** Patients among the recipients, so the compose screen can warn before sending. */
	@PostMapping("/recipients/check")
	public List<PatientRecipientView> checkRecipients(@AuthenticationPrincipal UserPrincipal p, @RequestBody RecipientsRequest r) {
		RoleGuard.requireOrgAccess(p, "inbox");
		Set<String> emails = new LinkedHashSet<>();
		for (List<String> list : java.util.Arrays.asList(r.to(), r.cc())) {
			if (list != null) {
				list.forEach(x -> MailAddresses.parse(x).forEach(a -> emails.add(a.email())));
			}
		}
		return sender.patientsAmong(p.organizationId(), emails).stream()
				.map(x -> new PatientRecipientView(x.id(), x.name(), x.email(), x.consentEmail(), x.doNotContact())).toList();
	}

	@GetMapping("/messages/{id}/attachments")
	public List<AttachmentView> attachments(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		return attachments.list(p, id).stream().map(a -> new AttachmentView(a.key(), a.name(), a.contentType(), a.size())).toList();
	}

	@GetMapping("/messages/{id}/attachments/download")
	public ResponseEntity<byte[]> download(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestParam String key) {
		FileData f = attachments.download(p, id, key);
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(f.name(), StandardCharsets.UTF_8).build().toString())
				.header("Cache-Control", "no-store")
				.header("X-Content-Type-Options", "nosniff")
				.contentType(MediaType.APPLICATION_OCTET_STREAM)
				.body(f.data());
	}

	/** A picture placed inside the email's text (cid: link). Images only, never run as a page. */
	@GetMapping("/messages/{id}/inline")
	public ResponseEntity<byte[]> inline(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestParam String cid) {
		FileData f = attachments.inline(p, id, cid);
		return ResponseEntity.ok()
				.header("Cache-Control", "private, max-age=3600")
				.header("X-Content-Type-Options", "nosniff")
				.header("Content-Security-Policy", "default-src 'none'")
				.contentType(MediaType.parseMediaType(f.contentType()))
				.body(f.data());
	}

	@PostMapping("/messages/{id}/attachments/vault")
	public OpsDtos.FileResponse saveToVault(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestParam String key, @RequestParam(required = false) UUID staffId) {
		return attachments.saveToVault(p, id, key, staffId);
	}
}
