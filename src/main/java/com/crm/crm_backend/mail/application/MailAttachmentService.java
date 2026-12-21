package com.crm.crm_backend.mail.application;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleTokens;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.application.MicrosoftTokens;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.mail.domain.MailMailbox;
import com.crm.crm_backend.mail.domain.MailMessage;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.mail.infrastructure.MailMessageRepository;
import com.crm.crm_backend.operations.api.dto.OpsDtos;
import com.crm.crm_backend.operations.application.DocumentService;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Attachments of an email, read from Gmail or Outlook when asked (Utessa keeps no copy), and saving one to the
 * Document Vault.
 */
@Service
public class MailAttachmentService {

	/** Same limit as Vault uploads. */
	static final long MAX_DOWNLOAD = 25L * 1024 * 1024;

	public record AttachmentInfo(String key, String name, String contentType, long size) {
	}

	public record FileData(String name, String contentType, byte[] data) {
	}

	private final MailMessageRepository messages;
	private final MailMailboxRepository mailboxes;
	private final CalConnectionRepository connections;
	private final GoogleTokens google;
	private final MicrosoftTokens microsoft;
	private final DocumentService documents;

	private final MailAccess access;

	public MailAttachmentService(MailMessageRepository messages, MailMailboxRepository mailboxes,
			CalConnectionRepository connections, GoogleTokens google, MicrosoftTokens microsoft, DocumentService documents,
			MailAccess access) {
		this.access = access;
		this.messages = messages;
		this.mailboxes = mailboxes;
		this.connections = connections;
		this.google = google;
		this.microsoft = microsoft;
		this.documents = documents;
	}

	// ── for the signed-in person ─────────────────────────────────────────

	public List<AttachmentInfo> list(UserPrincipal p, UUID messageId) {
		RoleGuard.requireOrgAccess(p, MailService.PERM);
		MailMessage m = mine(p, messageId);
		if (!m.isHasAttachments()) {
			return List.of();
		}
		return guarded(() -> list(connectionOf(m), m));
	}

	public FileData download(UserPrincipal p, UUID messageId, String key) {
		RoleGuard.requireOrgAccess(p, MailService.PERM);
		MailMessage m = mine(p, messageId);
		return guarded(() -> fetch(connectionOf(m), m, key));
	}

	/** A picture placed inside the email's text (logo, signature), by its Content-ID. Only images are served. */
	public FileData inline(UserPrincipal p, UUID messageId, String cid) {
		RoleGuard.requireOrgAccess(p, MailService.PERM);
		MailMessage m = mine(p, messageId);
		String want = cid == null ? "" : cid.trim().replaceAll("^<|>$", "").toLowerCase(java.util.Locale.ROOT);
		if (want.isEmpty()) {
			throw ApiException.badRequest("Choose a picture.");
		}
		FileData f = guarded(() -> fetchInline(connectionOf(m), m, want));
		if (f == null || !f.contentType().toLowerCase(java.util.Locale.ROOT).startsWith("image/")) {
			throw ApiException.notFound("Picture not found.");
		}
		return f;
	}

	private FileData fetchInline(CalConnection c, MailMessage m, String cid) {
		if (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
			String base = "/users/me/messages/" + GoogleClient.enc(m.getProviderMessageId());
			JsonNode part = findByContentId(google.gmailGet(c.getId(), base + "?format=full").path("payload"), cid);
			if (part == null || part.path("body").path("size").asLong(0) > MAX_DOWNLOAD) {
				return null;
			}
			String data = part.path("body").path("data").asText("");
			String attId = part.path("body").path("attachmentId").asText("");
			if (data.isBlank() && !attId.isBlank()) {
				data = google.gmailGet(c.getId(), base + "/attachments/" + GoogleClient.enc(attId)).path("data").asText("");
			}
			return new FileData(name(part.path("filename").asText(null)), type(part.path("mimeType").asText(null)), decodeUrl(data));
		}
		String base = "/me/messages/" + MailSendService.enc(m.getProviderMessageId()) + "/attachments";
		for (JsonNode a : microsoft.get(c.getId(), base + "?$select=id,name,contentType,size,isInline,contentId").path("value")) {
			String id = a.path("contentId").asText("").replaceAll("^<|>$", "").toLowerCase(java.util.Locale.ROOT);
			if (cid.equals(id) && a.path("size").asLong(0) <= MAX_DOWNLOAD) {
				JsonNode full = microsoft.get(c.getId(), base + "/" + MailSendService.enc(a.path("id").asText()));
				return new FileData(name(full.path("name").asText(null)), type(full.path("contentType").asText(null)),
						Base64.getMimeDecoder().decode(full.path("contentBytes").asText("")));
			}
		}
		return null;
	}

	private static JsonNode findByContentId(JsonNode part, String cid) {
		if (cid.equals(contentId(part))) {
			return part;
		}
		for (JsonNode p : part.path("parts")) {
			JsonNode hit = findByContentId(p, cid);
			if (hit != null) {
				return hit;
			}
		}
		return null;
	}

	/** A Gmail part's Content-ID without the angle brackets, lower case; "" when it has none. */
	private static String contentId(JsonNode part) {
		for (JsonNode h : part.path("headers")) {
			String n = h.path("name").asText("");
			if ("content-id".equalsIgnoreCase(n) || "x-attachment-id".equalsIgnoreCase(n)) {
				return h.path("value").asText("").trim().replaceAll("^<|>$", "").toLowerCase(java.util.Locale.ROOT);
			}
		}
		return "";
	}

	/** A picture shown inside the email text, not a file someone attached. */
	private static boolean inlinePart(JsonNode part) {
		if (contentId(part).isEmpty() || !part.path("mimeType").asText("").toLowerCase(java.util.Locale.ROOT).startsWith("image/")) {
			return false;
		}
		for (JsonNode h : part.path("headers")) {
			if ("content-disposition".equalsIgnoreCase(h.path("name").asText(""))) {
				return !h.path("value").asText("").toLowerCase(java.util.Locale.ROOT).startsWith("attachment");
			}
		}
		return true;
	}

	/**
	 * Saves one attachment to the Document Vault, on a staff member's or provider's record (needs Vault upload
	 * rights). Without {@code staffId}, the person the email is linked to is used, if it is staff or a provider.
	 */
	public OpsDtos.FileResponse saveToVault(UserPrincipal p, UUID messageId, String key, UUID staffId) {
		RoleGuard.requireOrgAccess(p, MailService.PERM);
		if (!documents.canWrite(p, "VAULT")) {
			throw ApiException.forbidden("Your role cannot add files to the Document Vault.");
		}
		MailMessage m = mine(p, messageId);
		if (staffId == null && (MailLinker.STAFF.equals(m.getLinkType()) || MailLinker.PROVIDER.equals(m.getLinkType()))) {
			staffId = m.getLinkId();
		}
		if (staffId == null) {
			throw ApiException.badRequest("Choose the staff member or provider whose record the file belongs to.");
		}
		UUID owner = staffId;
		FileData f = guarded(() -> fetch(connectionOf(m), m, key));
		String from = MailAddresses.display(m.getFromName(), m.getFromEmail());
		String notes = "From email \"" + (m.getSubject() == null ? "(no subject)" : m.getSubject()) + "\""
				+ (from.isBlank() ? "" : " from " + from) + ".";
		return documents.upload(p, "VAULT", new BytesFile(f), null, null, owner, "Email attachment", null, null,
				notes.length() > 1000 ? notes.substring(0, 1000) : notes, null);
	}

	// ── provider calls ───────────────────────────────────────────────────

	List<AttachmentInfo> list(CalConnection c, MailMessage m) {
		List<AttachmentInfo> out = new ArrayList<>();
		if (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
			JsonNode full = google.gmailGet(c.getId(), "/users/me/messages/" + GoogleClient.enc(m.getProviderMessageId()) + "?format=full");
			walk(full.path("payload"), out);
			return out;
		}
		JsonNode page = microsoft.get(c.getId(), "/me/messages/" + MailSendService.enc(m.getProviderMessageId())
				+ "/attachments?$select=id,name,contentType,size,isInline");
		for (JsonNode a : page.path("value")) {
			boolean file = "#microsoft.graph.fileAttachment".equals(a.path("@odata.type").asText(""));
			if (file && !a.path("isInline").asBoolean(false)) {
				out.add(new AttachmentInfo(a.path("id").asText(), name(a.path("name").asText(null)),
						type(a.path("contentType").asText(null)), a.path("size").asLong(0)));
			}
		}
		return out;
	}

	private static void walk(JsonNode part, List<AttachmentInfo> out) {
		String filename = part.path("filename").asText("");
		if (!filename.isBlank() && !inlinePart(part)) {
			out.add(new AttachmentInfo(part.path("partId").asText(), name(filename), type(part.path("mimeType").asText(null)),
					part.path("body").path("size").asLong(0)));
		}
		for (JsonNode p : part.path("parts")) {
			walk(p, out);
		}
	}

	FileData fetch(CalConnection c, MailMessage m, String key) {
		if (key == null || key.isBlank()) {
			throw ApiException.badRequest("Choose an attachment.");
		}
		if (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
			String base = "/users/me/messages/" + GoogleClient.enc(m.getProviderMessageId());
			JsonNode full = google.gmailGet(c.getId(), base + "?format=full");
			JsonNode part = findPart(full.path("payload"), key);
			if (part == null || part.path("filename").asText("").isBlank()) {
				throw ApiException.notFound("Attachment not found.");
			}
			if (part.path("body").path("size").asLong(0) > MAX_DOWNLOAD) {
				throw ApiException.badRequest("This attachment is too large to open from Utessa.");
			}
			String data = part.path("body").path("data").asText("");
			String attId = part.path("body").path("attachmentId").asText("");
			if (data.isBlank() && !attId.isBlank()) {
				data = google.gmailGet(c.getId(), base + "/attachments/" + GoogleClient.enc(attId)).path("data").asText("");
			}
			return new FileData(name(part.path("filename").asText(null)), type(part.path("mimeType").asText(null)), decodeUrl(data));
		}
		JsonNode a = microsoft.get(c.getId(), "/me/messages/" + MailSendService.enc(m.getProviderMessageId())
				+ "/attachments/" + MailSendService.enc(key));
		if (!"#microsoft.graph.fileAttachment".equals(a.path("@odata.type").asText(""))) {
			throw ApiException.badRequest("This attachment can only be opened in Outlook.");
		}
		if (a.path("size").asLong(0) > MAX_DOWNLOAD) {
			throw ApiException.badRequest("This attachment is too large to open from Utessa.");
		}
		return new FileData(name(a.path("name").asText(null)), type(a.path("contentType").asText(null)),
				Base64.getMimeDecoder().decode(a.path("contentBytes").asText("")));
	}

	private static JsonNode findPart(JsonNode part, String partId) {
		if (partId.equals(part.path("partId").asText(null))) {
			return part;
		}
		for (JsonNode p : part.path("parts")) {
			JsonNode hit = findPart(p, partId);
			if (hit != null) {
				return hit;
			}
		}
		return null;
	}

	// ── helpers ──────────────────────────────────────────────────────────

	private MailMessage mine(UserPrincipal p, UUID id) {
		return access.message(p, id);
	}

	private CalConnection connectionOf(MailMessage m) {
		MailMailbox box = mailboxes.findById(m.getMailboxId()).orElseThrow(() -> ApiException.notFound("Mailbox not found."));
		CalConnection c = connections.findById(box.getConnectionId()).orElse(null);
		if (!MailSyncService.hasMail(c)) {
			throw ApiException.conflict("Your email account needs to be connected again.");
		}
		return c;
	}

	private static <T> T guarded(java.util.function.Supplier<T> work) {
		try {
			return work.get();
		} catch (GoogleApiException ex) {
			throw ApiException.conflict("Gmail could not share the attachment: " + ex.getMessage());
		} catch (MicrosoftApiException ex) {
			throw ApiException.conflict("Outlook could not share the attachment: " + ex.getMessage());
		}
	}

	private static byte[] decodeUrl(String data) {
		if (data == null || data.isBlank()) {
			return new byte[0];
		}
		return Base64.getUrlDecoder().decode(data.replace('+', '-').replace('/', '_').replace("=", ""));
	}

	private static String name(String v) {
		String n = v == null || v.isBlank() ? "attachment" : v.replaceAll("[\\\\/\\r\\n\"]", "_").trim();
		return n.length() > 200 ? n.substring(0, 200) : n;
	}

	private static String type(String v) {
		return v == null || v.isBlank() || !v.contains("/") ? "application/octet-stream" : v.trim();
	}

	/** An attachment handed to the Vault upload, which takes uploaded files. */
	private record BytesFile(FileData f) implements MultipartFile {
		@Override
		public String getName() {
			return "file";
		}

		@Override
		public String getOriginalFilename() {
			return f.name();
		}

		@Override
		public String getContentType() {
			return f.contentType();
		}

		@Override
		public boolean isEmpty() {
			return f.data().length == 0;
		}

		@Override
		public long getSize() {
			return f.data().length;
		}

		@Override
		public byte[] getBytes() {
			return f.data();
		}

		@Override
		public InputStream getInputStream() {
			return new ByteArrayInputStream(f.data());
		}

		@Override
		public void transferTo(java.io.File dest) throws java.io.IOException {
			java.nio.file.Files.write(dest.toPath(), f.data());
		}
	}
}
