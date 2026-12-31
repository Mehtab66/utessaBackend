package com.crm.crm_backend.mail.application;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleTokens;
import com.crm.crm_backend.calendar.application.MicrosoftClient;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.application.MicrosoftTokens;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.crm.infrastructure.ActivityRepository;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.mail.application.MailAddresses.Address;
import com.crm.crm_backend.mail.domain.MailMailbox;
import com.crm.crm_backend.mail.domain.MailMessage;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.mail.infrastructure.MailMessageRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Copies new mail (received and sent) from each person's Gmail or Outlook into Utessa and links it to records.
 *
 * <p>The first sync reads the last {@link #FIRST_SYNC} of mail; later syncs read from a day before the last one
 * (already-copied messages are skipped). At most {@link #MAX_NEW} new messages are copied per run. Mail is only
 * read: nothing in the mailbox is changed.</p>
 */
@Service
public class MailSyncService {

	private static final Logger log = LoggerFactory.getLogger(MailSyncService.class);
	static final Duration FIRST_SYNC = Duration.ofDays(30);
	static final Duration OVERLAP = Duration.ofDays(1);
	static final int MAX_NEW = 200;
	static final int MAX_BODY = 100_000;
	private static final String MS_SELECT = "id,conversationId,subject,bodyPreview,body,from,toRecipients,ccRecipients,"
			+ "receivedDateTime,sentDateTime,hasAttachments,isRead,isDraft";

	private final MailMailboxRepository mailboxes;
	private final MailMessageRepository messages;
	private final CalConnectionRepository connections;
	private final GoogleTokens google;
	private final MicrosoftTokens microsoft;
	private final MailLinker linker;
	private final UserRepository users;
	private final ActivityRepository activities;
	private final TransactionTemplate tx;
	private final ConcurrentHashMap<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();

	public MailSyncService(MailMailboxRepository mailboxes, MailMessageRepository messages,
			CalConnectionRepository connections, GoogleTokens google, MicrosoftTokens microsoft, MailLinker linker,
			UserRepository users, ActivityRepository activities, PlatformTransactionManager txManager) {
		this.mailboxes = mailboxes;
		this.messages = messages;
		this.connections = connections;
		this.google = google;
		this.microsoft = microsoft;
		this.linker = linker;
		this.users = users;
		this.activities = activities;
		this.tx = new TransactionTemplate(txManager);
	}

	/** True when this connection was given mail access. */
	public static boolean hasMail(CalConnection c) {
		if (c == null || !c.isConnected() || c.getScopes() == null) {
			return false;
		}
		if (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
			return c.getScopes().contains(GoogleClient.SCOPE_GMAIL_READ);
		}
		return CalConnection.PROVIDER_MICROSOFT.equals(c.getProvider()) && MicrosoftClient.hasMail(c.getScopes());
	}

	/** The mailbox for a connection with mail access, created on first use. Null when mail isn't granted. */
	public MailMailbox ensureMailbox(CalConnection c) {
		if (!hasMail(c)) {
			return null;
		}
		return tx.execute(s -> {
			MailMailbox box = mailboxes.findByConnectionId(c.getId()).orElseGet(() -> {
				MailMailbox n = new MailMailbox();
				n.setOrganizationId(c.getOrganizationId());
				// A team mailbox belongs to no single person: access comes from its member list.
				n.setUserId(c.isTeam() ? null : c.getUserId());
				n.setTeam(c.isTeam());
				n.setName(c.isTeam() ? c.getAccountEmail() : null);
				n.setConnectionId(c.getId());
				n.setProvider(c.getProvider());
				return n;
			});
			// Same connection row, different Gmail or Outlook account: the old copies must not mix in.
			if (box.getId() != null && accountChanged(box.getAccountEmail(), c.getAccountEmail())) {
				resetMailbox(box);
			}
			box.setAccountEmail(c.getAccountEmail());
			return mailboxes.save(box);
		});
	}

	/**
	 * Drops every copied email of this connection. Used when the person signs in with a different Google or
	 * Microsoft account, so Inbox starts empty and the next sync reads the new mailbox from scratch.
	 */
	public void dropCopiedMail(UUID connectionId) {
		if (connectionId == null) {
			return;
		}
		tx.executeWithoutResult(s -> mailboxes.findByConnectionId(connectionId).ifPresent(this::resetMailbox));
	}

	private static boolean accountChanged(String previous, String next) {
		if (previous == null || previous.isBlank() || next == null || next.isBlank()) {
			return false;
		}
		return !previous.trim().equalsIgnoreCase(next.trim());
	}

	/** Removes copied mail and the patient-timeline entries that came from it, then starts a fresh first sync. */
	private void resetMailbox(MailMailbox box) {
		for (MailMessage m : messages.findByMailboxId(box.getId())) {
			if (m.getActivityId() != null) {
				activities.findById(m.getActivityId()).ifPresent(activities::delete);
			}
		}
		messages.deleteByMailboxId(box.getId());
		box.setSyncedThrough(null);
		box.setLastSyncedAt(null);
		box.setLastSyncError(null);
		box.setSyncStatus(MailMailbox.NOT_SYNCED);
		mailboxes.save(box);
	}

	public record Result(boolean skipped, int added, int linked, String error) {
	}

	/** One sync of one mailbox. Never throws: errors are kept on the mailbox. */
	public Result sync(UUID mailboxId) {
		ReentrantLock lock = locks.computeIfAbsent(mailboxId, k -> new ReentrantLock());
		if (!lock.tryLock()) {
			return new Result(true, 0, 0, null);
		}
		try {
			return syncLocked(mailboxId);
		} finally {
			lock.unlock();
		}
	}

	private Result syncLocked(UUID mailboxId) {
		MailMailbox box = mailboxes.findById(mailboxId).orElse(null);
		if (box == null) {
			return new Result(true, 0, 0, null);
		}
		CalConnection c = connections.findById(box.getConnectionId()).orElse(null);
		if (!hasMail(c)) {
			return fail(box, c != null && !c.isConnected() ? "Your account needs to be connected again."
					: "Utessa doesn't have permission to read this mailbox. Connect email again.");
		}
		Instant started = Instant.now();
		Instant since = box.getSyncedThrough() == null ? started.minus(FIRST_SYNC) : box.getSyncedThrough().minus(OVERLAP);
		List<MailMessage> fresh;
		boolean[] partial = { false };
		try {
			fresh = CalConnection.PROVIDER_GOOGLE.equals(c.getProvider()) ? readGmail(box, c, since, partial) : readOutlook(box, c, since);
		} catch (GoogleApiException ex) {
			if (rateLimited(ex)) {
				return fail(box, "Google is limiting how fast Utessa can read this mailbox. Utessa will try again in a few minutes.");
			}
			return fail(box, ex.status() == 403 ? "Google refused to share this mailbox (" + ex.getMessage() + ")."
					: "Gmail could not be read: " + ex.getMessage());
		} catch (MicrosoftApiException ex) {
			return fail(box, ex.status() == 403 ? "Microsoft refused to share this mailbox (" + ex.getMessage() + ")."
					: "Outlook mail could not be read: " + ex.getMessage());
		} catch (ApiException ex) {
			return fail(box, ex.getMessage());
		} catch (RuntimeException ex) {
			log.warn("Mail sync failed for mailbox {}: {}", mailboxId, ex.toString());
			return fail(box, "Mail could not be read right now. Utessa will try again.");
		}
		String actor = actorName(c);
		int[] linked = { 0 };
		tx.executeWithoutResult(s -> {
			// Recheck: another sync may have copied some of these meanwhile.
			Set<String> ids = new HashSet<>();
			fresh.forEach(m -> ids.add(m.getProviderMessageId()));
			Set<String> known = ids.isEmpty() ? Set.of() : messages.findKnownIds(box.getId(), ids);
			List<MailMessage> toSave = fresh.stream().filter(m -> !known.contains(m.getProviderMessageId())).toList();
			// Also try again on recent unlinked mail: the record may have been added since.
			List<MailMessage> retry = messages.findByMailboxIdAndLinkManualFalseAndLinkIdIsNullAndSentAtAfterOrderBySentAtDesc(
					box.getId(), started.minus(Duration.ofDays(90)), PageRequest.of(0, 300));
			List<MailMessage> all = new ArrayList<>(toSave);
			all.addAll(retry);
			Set<String> addresses = new HashSet<>();
			all.forEach(m -> addresses.addAll(MailLinker.candidates(m, box.getAccountEmail())));
			Map<String, MailLinker.Match> matches = linker.match(box.getOrganizationId(), addresses);
			for (MailMessage m : toSave) {
				messages.save(m);
			}
			for (MailMessage m : all) {
				if (linker.autoLink(m, box.getAccountEmail(), matches, actor)) {
					linked[0]++;
					messages.save(m);
				}
			}
			MailMailbox b = mailboxes.findById(box.getId()).orElseThrow();
			// Stopped early (Google's speed limit): keep the old point, so the next run reads the rest.
			if (!partial[0]) {
				b.setSyncedThrough(started);
			}
			b.setLastSyncedAt(Instant.now());
			b.setSyncStatus(MailMailbox.OK);
			b.setLastSyncError(null);
			mailboxes.save(b);
		});
		return new Result(false, fresh.size(), linked[0], null);
	}

	private Result fail(MailMailbox box, String error) {
		tx.executeWithoutResult(s -> mailboxes.findById(box.getId()).ifPresent(b -> {
			b.setSyncStatus(MailMailbox.ERROR);
			b.setLastSyncError(error.length() > 500 ? error.substring(0, 500) : error);
			b.setLastSyncedAt(Instant.now());
			mailboxes.save(b);
		}));
		return new Result(false, 0, 0, error);
	}

	private String actorName(CalConnection c) {
		if (c.isTeam()) {
			return "Team mailbox " + (c.getAccountEmail() == null ? "" : c.getAccountEmail());
		}
		String name = users.findById(c.getUserId()).map(u -> u.getFullName()).orElse(null);
		if (name != null && !name.isBlank()) {
			return name;
		}
		return c.getAccountName() != null ? c.getAccountName() : c.getAccountEmail();
	}

	// ── Gmail ────────────────────────────────────────────────────────────

	/** Google's per-minute or per-second limit (429, or 403 with a rate or quota reason). */
	static boolean rateLimited(GoogleApiException ex) {
		if (ex.status() == 429) {
			return true;
		}
		String reason = ex.reason() == null ? "" : ex.reason();
		String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
		return ex.status() == 403 && (reason.contains("ateLimit") || reason.contains("quota")
				|| msg.contains("quota exceeded") || msg.contains("rate limit"));
	}

	/** Pause between message reads, to stay under Gmail's per-user speed limit. */
	static long gmailPauseMillis = 60;

	/**
	 * Reads new Gmail messages. If Google's speed limit stops it partway, it keeps what it already read and sets
	 * {@code partial[0]}, so they are saved now and the rest come on the next run.
	 */
	private List<MailMessage> readGmail(MailMailbox box, CalConnection c, Instant since, boolean[] partial) {
		String q = "{in:inbox in:sent} -in:chats after:" + since.getEpochSecond();
		List<String> ids = new ArrayList<>();
		String pageToken = null;
		int pages = 0;
		do {
			JsonNode page = google.gmailGet(c.getId(), "/users/me/messages?maxResults=100&q=" + GoogleClient.enc(q)
					+ (pageToken == null ? "" : "&pageToken=" + GoogleClient.enc(pageToken)));
			for (JsonNode m : page.path("messages")) {
				ids.add(m.path("id").asText());
			}
			pageToken = page.path("nextPageToken").asText(null);
			pages++;
		} while (pageToken != null && !pageToken.isBlank() && pages < 10);
		List<String> newIds = unknown(box, ids);
		List<MailMessage> out = new ArrayList<>();
		for (String id : newIds) {
			JsonNode full;
			try {
				full = google.gmailGet(c.getId(), "/users/me/messages/" + GoogleClient.enc(id) + "?format=full");
			} catch (GoogleApiException ex) {
				if (!rateLimited(ex) || out.isEmpty()) {
					throw ex;
				}
				log.info("Gmail speed limit reached for mailbox {} after {} messages; the rest come next run.", box.getId(), out.size());
				partial[0] = true;
				break;
			}
			pause();
			MailMessage m = fromGmail(box, full);
			if (m != null) {
				out.add(m);
			}
		}
		return out;
	}

	private static void pause() {
		if (gmailPauseMillis <= 0) {
			return;
		}
		try {
			Thread.sleep(gmailPauseMillis);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * Reads the formatted version of one email from Gmail or Outlook (for emails copied before Utessa kept it).
	 * Returns "" when it has none, or null when the mailbox can't be read right now.
	 */
	public String fetchHtml(MailMessage m) {
		MailMailbox box = mailboxes.findById(m.getMailboxId()).orElse(null);
		CalConnection c = box == null ? null : connections.findById(box.getConnectionId()).orElse(null);
		if (!hasMail(c)) {
			return null;
		}
		try {
			if (CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
				JsonNode full = google.gmailGet(c.getId(), "/users/me/messages/" + GoogleClient.enc(m.getProviderMessageId()) + "?format=full");
				MailMessage fresh = fromGmail(box, full);
				return fresh == null ? "" : fresh.getBodyHtml();
			}
			JsonNode o = microsoft.get(c.getId(), "/me/messages/" + GoogleClient.enc(m.getProviderMessageId()) + "?$select=body");
			JsonNode body = o.path("body");
			return "html".equalsIgnoreCase(body.path("contentType").asText("")) ? MailHtml.clean(body.path("content").asText("")) : "";
		} catch (RuntimeException ex) {
			log.info("Could not read the formatted email {}: {}", m.getId(), ex.toString());
			return null;
		}
	}

	static MailMessage fromGmail(MailMailbox box, JsonNode g) {
		Set<String> labels = new HashSet<>();
		g.path("labelIds").forEach(l -> labels.add(l.asText()));
		if (labels.contains("DRAFT") || labels.contains("SPAM") || labels.contains("TRASH") || labels.contains("CHAT")) {
			return null;
		}
		Map<String, String> headers = new HashMap<>();
		for (JsonNode h : g.path("payload").path("headers")) {
			headers.putIfAbsent(h.path("name").asText("").toLowerCase(Locale.ROOT), h.path("value").asText(""));
		}
		MailMessage m = base(box);
		m.setProviderMessageId(g.path("id").asText());
		m.setThreadId(blankToNull(g.path("threadId").asText(null)));
		m.setFolder(labels.contains("SENT") ? MailMessage.SENT : MailMessage.INBOX);
		List<Address> from = MailAddresses.parse(headers.get("from"));
		if (!from.isEmpty()) {
			m.setFromEmail(cut(from.get(0).email(), 320));
			m.setFromName(cut(from.get(0).name(), 255));
		}
		m.setToList(MailAddresses.join(MailAddresses.parse(headers.get("to"))));
		m.setCcList(MailAddresses.join(MailAddresses.parse(headers.get("cc"))));
		m.setSubject(cut(blankToNull(headers.get("subject")), 500));
		m.setSnippet(cut(blankToNull(HtmlUtils.htmlUnescape(g.path("snippet").asText(""))), 500));
		long ms = g.path("internalDate").asLong(0);
		m.setSentAt(ms > 0 ? Instant.ofEpochMilli(ms) : Instant.now());
		m.setRead(m.getFolder().equals(MailMessage.SENT) || !labels.contains("UNREAD"));
		StringBuilder plain = new StringBuilder();
		StringBuilder html = new StringBuilder();
		boolean[] attach = { false };
		walk(g.path("payload"), plain, html, attach);
		String body = plain.length() > 0 ? plain.toString() : htmlToText(html.toString());
		m.setBodyText(cut(blankToNull(body), MAX_BODY));
		m.setBodyHtml(MailHtml.clean(html.toString()));
		m.setHasAttachments(attach[0]);
		return m;
	}

	private static void walk(JsonNode part, StringBuilder plain, StringBuilder html, boolean[] attach) {
		String mime = part.path("mimeType").asText("").toLowerCase(Locale.ROOT);
		String filename = part.path("filename").asText("");
		JsonNode body = part.path("body");
		if (!filename.isBlank() || body.hasNonNull("attachmentId") && !mime.startsWith("text/")) {
			attach[0] = true;
		} else if (mime.equals("text/plain") && plain.length() == 0) {
			plain.append(decode(body.path("data").asText("")));
		} else if (mime.equals("text/html") && html.length() == 0) {
			html.append(decode(body.path("data").asText("")));
		}
		for (JsonNode p : part.path("parts")) {
			walk(p, plain, html, attach);
		}
	}

	private static String decode(String data) {
		if (data == null || data.isBlank()) {
			return "";
		}
		try {
			return new String(Base64.getUrlDecoder().decode(data.replace('+', '-').replace('/', '_').replace("=", "")),
					StandardCharsets.UTF_8);
		} catch (IllegalArgumentException ex) {
			return "";
		}
	}

	// ── Outlook (Microsoft Graph) ────────────────────────────────────────

	private List<MailMessage> readOutlook(MailMailbox box, CalConnection c, Instant since) {
		Map<String, MailMessage> found = new LinkedHashMap<>();
		readOutlookFolder(box, c, "inbox", MailMessage.INBOX, since, found);
		readOutlookFolder(box, c, "sentitems", MailMessage.SENT, since, found);
		List<String> newIds = unknown(box, new ArrayList<>(found.keySet()));
		return newIds.stream().map(found::get).toList();
	}

	private void readOutlookFolder(MailMailbox box, CalConnection c, String folder, String as, Instant since,
			Map<String, MailMessage> into) {
		String filter = "receivedDateTime ge " + since.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		String next = "/me/mailFolders/" + folder + "/messages?$top=50&$orderby=" + enc("receivedDateTime desc")
				+ "&$filter=" + enc(filter) + "&$select=" + enc(MS_SELECT);
		int pages = 0;
		Function<String, JsonNode> get = path -> microsoft.get(c.getId(), path);
		while (next != null && pages < 6 && into.size() < MAX_NEW * 2) {
			JsonNode page = get.apply(next);
			for (JsonNode o : page.path("value")) {
				MailMessage m = fromOutlook(box, o, as);
				if (m != null) {
					into.putIfAbsent(m.getProviderMessageId(), m);
				}
			}
			next = page.path("@odata.nextLink").asText(null);
			pages++;
		}
	}

	static MailMessage fromOutlook(MailMailbox box, JsonNode o, String folder) {
		if (o.path("isDraft").asBoolean(false)) {
			return null;
		}
		MailMessage m = base(box);
		m.setProviderMessageId(o.path("id").asText());
		m.setThreadId(cut(blankToNull(o.path("conversationId").asText(null)), 255));
		m.setFolder(folder);
		JsonNode from = o.path("from").path("emailAddress");
		m.setFromEmail(cut(lower(blankToNull(from.path("address").asText(null))), 320));
		m.setFromName(cut(blankToNull(from.path("name").asText(null)), 255));
		m.setToList(MailAddresses.join(recipients(o.path("toRecipients"))));
		m.setCcList(MailAddresses.join(recipients(o.path("ccRecipients"))));
		m.setSubject(cut(blankToNull(o.path("subject").asText(null)), 500));
		m.setSnippet(cut(blankToNull(o.path("bodyPreview").asText(null)), 500));
		String when = o.path(MailMessage.SENT.equals(folder) ? "sentDateTime" : "receivedDateTime").asText(null);
		m.setSentAt(parseInstant(when));
		m.setRead(MailMessage.SENT.equals(folder) || o.path("isRead").asBoolean(false));
		JsonNode body = o.path("body");
		String content = body.path("content").asText("");
		boolean isHtml = "html".equalsIgnoreCase(body.path("contentType").asText(""));
		m.setBodyText(cut(blankToNull(isHtml ? htmlToText(content) : content), MAX_BODY));
		m.setBodyHtml(isHtml ? MailHtml.clean(content) : "");
		m.setHasAttachments(o.path("hasAttachments").asBoolean(false));
		return m;
	}

	private static List<Address> recipients(JsonNode list) {
		List<Address> out = new ArrayList<>();
		for (JsonNode r : list) {
			String email = r.path("emailAddress").path("address").asText(null);
			if (email != null && email.contains("@")) {
				out.add(new Address(blankToNull(r.path("emailAddress").path("name").asText(null)), email.trim().toLowerCase(Locale.ROOT)));
			}
		}
		return out;
	}

	// ── helpers ──────────────────────────────────────────────────────────

	/** Ids this mailbox doesn't have yet, newest first, at most {@link #MAX_NEW}. */
	private List<String> unknown(MailMailbox box, List<String> ids) {
		if (ids.isEmpty()) {
			return List.of();
		}
		Set<String> known = new HashSet<>();
		for (int i = 0; i < ids.size(); i += 500) {
			known.addAll(messages.findKnownIds(box.getId(), ids.subList(i, Math.min(ids.size(), i + 500))));
		}
		return ids.stream().filter(id -> !known.contains(id)).distinct().limit(MAX_NEW).toList();
	}

	private static MailMessage base(MailMailbox box) {
		MailMessage m = new MailMessage();
		m.setOrganizationId(box.getOrganizationId());
		m.setMailboxId(box.getId());
		m.setUserId(box.getUserId());
		return m;
	}

	/** Plain text from an HTML body: line breaks kept, tags and styles dropped. */
	static String htmlToText(String html) {
		if (html == null || html.isBlank()) {
			return "";
		}
		String t = html.replaceAll("(?is)<(style|script|head)[^>]*>.*?</\\1>", " ")
				.replaceAll("(?i)<br\\s*/?>", "\n")
				.replaceAll("(?i)</(p|div|tr|li|h[1-6]|blockquote)>", "\n")
				.replaceAll("(?s)<[^>]+>", "");
		t = HtmlUtils.htmlUnescape(t).replace('\u00a0', ' ');
		t = t.replaceAll("[ \\t]+\n", "\n").replaceAll("\n{3,}", "\n\n");
		return t.trim();
	}

	private static Instant parseInstant(String v) {
		if (v == null || v.isBlank()) {
			return Instant.now();
		}
		try {
			return Instant.parse(v.endsWith("Z") || v.contains("+") ? v : v + "Z");
		} catch (RuntimeException ex) {
			return Instant.now();
		}
	}

	private static String enc(String v) {
		return GoogleClient.enc(v).replace("+", "%20");
	}

	private static String lower(String v) {
		return v == null ? null : v.toLowerCase(Locale.ROOT);
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v.trim();
	}

	private static String cut(String v, int max) {
		return v == null || v.length() <= max ? v : v.substring(0, max);
	}
}
