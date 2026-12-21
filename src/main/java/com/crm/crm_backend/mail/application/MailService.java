package com.crm.crm_backend.mail.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.api.CalendarDtos.AuthorizeResponse;
import com.crm.crm_backend.calendar.application.CalendarSettingsService;
import com.crm.crm_backend.calendar.application.GoogleCalendarService;
import com.crm.crm_backend.calendar.application.GoogleConfig;
import com.crm.crm_backend.calendar.application.MicrosoftCalendarService;
import com.crm.crm_backend.calendar.application.MicrosoftConfig;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.mail.api.MailDtos.InboxCounts;
import com.crm.crm_backend.mail.api.MailDtos.InboxStatus;
import com.crm.crm_backend.mail.api.MailDtos.TeamView;
import com.crm.crm_backend.mail.api.MailDtos.LinkRequest;
import com.crm.crm_backend.mail.api.MailDtos.LinkView;
import com.crm.crm_backend.mail.api.MailDtos.MailboxStatus;
import com.crm.crm_backend.mail.api.MailDtos.MessageDetail;
import com.crm.crm_backend.mail.api.MailDtos.MessagePage;
import com.crm.crm_backend.mail.api.MailDtos.MessageSummary;
import com.crm.crm_backend.mail.api.MailDtos.ProviderStatus;
import com.crm.crm_backend.mail.api.MailDtos.RecordOption;
import com.crm.crm_backend.mail.api.MailDtos.SyncResponse;
import com.crm.crm_backend.mail.domain.MailMailbox;
import com.crm.crm_backend.mail.domain.MailMessage;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.mail.infrastructure.MailMessageRepository;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * The Inbox for the signed-in person: their own mailboxes, plus team mailboxes they are a member of. Nobody, the
 * owner included, can read another person's own mail here. Linked emails to patients also show on the patient's timeline (subject and preview).
 */
@Service
public class MailService {

	/** Every member has the Inbox (always on). */
	static final String PERM = "inbox";

	/** The permission a person needs to open each kind of linked record. Null: everyone can. */
	static final Map<String, String> OPEN_PERM = Map.of(
			MailLinker.PATIENT, "patients",
			MailLinker.PARTNER, "referrals",
			MailLinker.PROVIDER, "creds",
			MailLinker.STAFF, "staff",
			MailLinker.VENDOR, "vendors");

	private final MailMailboxRepository mailboxes;
	private final MailMessageRepository messages;
	private final CalConnectionRepository connections;
	private final MailSyncService sync;
	private final MailLinker linker;
	private final GoogleCalendarService google;
	private final MicrosoftCalendarService microsoft;
	private final GoogleConfig googleConfig;
	private final MicrosoftConfig microsoftConfig;
	private final CalendarSettingsService settings;
	private final UserRepository users;
	private final MailAccess access;

	public MailService(MailMailboxRepository mailboxes, MailMessageRepository messages,
			CalConnectionRepository connections, MailSyncService sync, MailLinker linker, GoogleCalendarService google,
			MicrosoftCalendarService microsoft, GoogleConfig googleConfig, MicrosoftConfig microsoftConfig,
			CalendarSettingsService settings, UserRepository users, MailAccess access) {
		this.access = access;
		this.mailboxes = mailboxes;
		this.messages = messages;
		this.connections = connections;
		this.sync = sync;
		this.linker = linker;
		this.google = google;
		this.microsoft = microsoft;
		this.googleConfig = googleConfig;
		this.microsoftConfig = microsoftConfig;
		this.settings = settings;
		this.users = users;
	}

	// ── status and connect ───────────────────────────────────────────────

	public InboxStatus status(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		List<CalConnection> mine = connections.findByOrganizationIdAndUserId(p.organizationId(), p.userId());
		List<ProviderStatus> providers = new ArrayList<>();
		providers.add(provider(CalConnection.PROVIDER_GOOGLE, mine,
				googleConfig.isConfigured() && settings.googleEnabled(p.organizationId())));
		providers.add(provider(CalConnection.PROVIDER_MICROSOFT, mine,
				microsoftConfig.isConfigured() && settings.microsoftEnabled(p.organizationId())));
		for (CalConnection c : mine) {
			sync.ensureMailbox(c);
		}
		List<MailboxStatus> boxes = new ArrayList<>();
		for (MailMailbox b : mailboxes.findByOrganizationIdAndUserIdOrderByProviderAsc(p.organizationId(), p.userId())) {
			CalConnection c = mine.stream().filter(x -> x.getId().equals(b.getConnectionId())).findFirst().orElse(null);
			if (MailSyncService.hasMail(c)) {
				boxes.add(new MailboxStatus(b.getId(), b.getProvider(), b.getAccountEmail(), b.getSyncStatus(),
						b.getLastSyncedAt(), b.getLastSyncError(), MailSendService.canSend(c), false, null, 0, 0, false, null));
			}
		}
		long unread = messages.countByOrganizationIdAndUserIdAndFolderAndReadFalse(p.organizationId(), p.userId(), MailMessage.INBOX);
		List<MailboxStatus> team = new ArrayList<>();
		for (MailMailbox b : access.teamBoxes(p.organizationId(), p.userId())) {
			CalConnection c = connections.findById(b.getConnectionId()).orElse(null);
			boolean connected = c != null && c.isConnected();
			team.add(new MailboxStatus(b.getId(), b.getProvider(), b.getAccountEmail(), b.getSyncStatus(),
					b.getLastSyncedAt(), connected ? b.getLastSyncError() : (c == null ? null : c.getLastError()),
					MailSendService.canSend(c), true, b.getName(), messages.countTeamUnread(List.of(b.getId())),
					messages.countAssigned(p.organizationId(), List.of(b.getId()), p.userId()), !connected,
					access.members(b.getId()).stream().map(x -> new com.crm.crm_backend.mail.api.MailDtos.PersonView(x.id(), x.name(), x.email())).toList()));
		}
		return new InboxStatus(providers, boxes, unread, team, MailTeamService.canManage(p));
	}

	/** Counts for the top bar and the dashboard: own unread, team unread, and team emails given to the person. */
	@Transactional(readOnly = true)
	public InboxCounts counts(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		long unread = messages.countByOrganizationIdAndUserIdAndFolderAndReadFalse(p.organizationId(), p.userId(), MailMessage.INBOX);
		List<UUID> team = access.teamBoxes(p.organizationId(), p.userId()).stream().map(MailMailbox::getId).toList();
		boolean own = !mailboxes.findByOrganizationIdAndUserIdOrderByProviderAsc(p.organizationId(), p.userId()).isEmpty();
		if (team.isEmpty()) {
			return new InboxCounts(unread, 0, 0, own);
		}
		return new InboxCounts(unread, messages.countTeamUnread(team), messages.countAssigned(p.organizationId(), team, p.userId()), true);
	}

	private static ProviderStatus provider(String provider, List<CalConnection> mine, boolean available) {
		CalConnection c = mine.stream().filter(x -> provider.equals(x.getProvider())).findFirst().orElse(null);
		return new ProviderStatus(provider, available, c != null && c.isConnected(), MailSyncService.hasMail(c),
				c != null && !c.isConnected(), c == null ? null : c.getAccountEmail(), MailSendService.canSend(c));
	}

	/** The sign-in link that adds mail access to the person's Google or Microsoft connection (calendar stays). */
	public AuthorizeResponse connectUrl(UserPrincipal p, String provider) {
		RoleGuard.requireOrgAccess(p, PERM);
		String which = provider == null ? "" : provider.toUpperCase(Locale.ROOT);
		if (CalConnection.PROVIDER_GOOGLE.equals(which)) {
			return google.authorizeUrl(p, false, true);
		}
		if (CalConnection.PROVIDER_MICROSOFT.equals(which)) {
			return microsoft.authorizeUrl(p, true);
		}
		throw ApiException.badRequest("Choose Google or Microsoft.");
	}

	/** Syncs every mailbox of the signed-in person now. */
	public SyncResponse syncNow(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, PERM);
		int added = 0;
		int linked = 0;
		List<String> errors = new ArrayList<>();
		List<UUID> boxIds = new ArrayList<>();
		for (CalConnection c : connections.findByOrganizationIdAndUserId(p.organizationId(), p.userId())) {
			MailMailbox box = sync.ensureMailbox(c);
			if (box != null) {
				boxIds.add(box.getId());
			}
		}
		// Team mailboxes the person is a member of.
		access.teamBoxes(p.organizationId(), p.userId()).forEach(b -> boxIds.add(b.getId()));
		for (UUID boxId : boxIds) {
			MailSyncService.Result r = sync.sync(boxId);
			added += r.added();
			linked += r.linked();
			if (r.error() != null) {
				errors.add(r.error());
			}
		}
		return new SyncResponse(added, linked, errors, status(p));
	}

	// ── messages ─────────────────────────────────────────────────────────

	@Transactional(readOnly = true)
	public MessagePage list(UserPrincipal p, String folder, String q, boolean unread, Boolean linked, int page, int size) {
		return list(p, folder, q, unread, linked, page, size, null, null, null);
	}

	/**
	 * {@code mailboxId}: a team mailbox (null = the person's own mail). Team only: {@code status} OPEN, DONE or
	 * empty for all; {@code assigned} "me" (given to the person) or "none" (nobody has it yet).
	 */
	@Transactional(readOnly = true)
	public MessagePage list(UserPrincipal p, String folder, String q, boolean unread, Boolean linked, int page, int size,
			UUID mailboxId, String status, String assigned) {
		RoleGuard.requireOrgAccess(p, PERM);
		String f = MailMessage.SENT.equalsIgnoreCase(folder) ? MailMessage.SENT : MailMessage.INBOX;
		int s = Math.max(10, Math.min(100, size));
		String text = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
		MailMailbox box = mailboxId == null ? null : access.box(p, mailboxId);
		Page<MailMessage> res;
		if (box != null && box.isTeam()) {
			String st = status == null ? "" : status.toUpperCase(Locale.ROOT);
			if (!List.of("", "OPEN", "DONE").contains(st)) {
				st = "";
			}
			res = messages.searchTeam(p.organizationId(), box.getId(), f, unread, st, "me".equals(assigned) ? p.userId() : null,
					"none".equals(assigned), linked, text, PageRequest.of(Math.max(0, page), s));
		} else {
			res = messages.search(p.organizationId(), p.userId(), f, unread, linked, text, PageRequest.of(Math.max(0, page), s));
		}
		Map<UUID, MailMailbox> boxes = boxes(p);
		Map<UUID, String> names = names(res.getContent());
		return new MessagePage(res.getContent().stream().map(m -> summary(p, m, boxes, names)).toList(),
				res.getTotalElements(), res.getNumber(), s);
	}

	/** Gives a team email to a member, or to nobody ({@code userId} null). */
	@Transactional
	public MessageDetail assign(UserPrincipal p, UUID id, UUID userId) {
		RoleGuard.requireOrgAccess(p, PERM);
		MailMessage m = mineOr404(p, id);
		if (m.getUserId() != null) {
			throw ApiException.badRequest("Only emails in a team mailbox can be assigned.");
		}
		if (userId != null && !access.isMember(m.getMailboxId(), userId)) {
			throw ApiException.badRequest("Choose someone who can use this team mailbox.");
		}
		m.setAssignedUserId(userId);
		m.setAssignedAt(userId == null ? null : java.time.Instant.now());
		return detail(p, messages.save(m));
	}

	/** Marks a team email done (handled) or open again. */
	@Transactional
	public MessageDetail done(UserPrincipal p, UUID id, boolean done) {
		RoleGuard.requireOrgAccess(p, PERM);
		MailMessage m = mineOr404(p, id);
		if (m.getUserId() != null) {
			throw ApiException.badRequest("Only emails in a team mailbox can be marked done.");
		}
		m.setDone(done);
		m.setDoneAt(done ? java.time.Instant.now() : null);
		m.setDoneByUserId(done ? p.userId() : null);
		if (done) {
			m.setRead(true);
		}
		return detail(p, messages.save(m));
	}

	/** Opens one email; opening marks it read in Utessa. */
	@Transactional
	public MessageDetail open(UserPrincipal p, UUID id) {
		RoleGuard.requireOrgAccess(p, PERM);
		MailMessage m = mineOr404(p, id);
		boolean changed = false;
		if (!m.isRead()) {
			m.setRead(true);
			changed = true;
		}
		// Emails copied before Utessa kept the formatted version: read it once now.
		if (m.getBodyHtml() == null) {
			String html = sync.fetchHtml(m);
			if (html != null) {
				m.setBodyHtml(html);
				changed = true;
			}
		}
		if (changed) {
			m = messages.save(m);
		}
		return detail(p, m);
	}

	@Transactional
	public MessageSummary markRead(UserPrincipal p, UUID id, boolean read) {
		RoleGuard.requireOrgAccess(p, PERM);
		MailMessage m = mineOr404(p, id);
		m.setRead(read);
		MailMessage saved = messages.save(m);
		return summary(p, saved, boxes(p), names(List.of(saved)));
	}

	/** Links an email to a record by hand, or clears the link (type null). */
	@Transactional
	public MessageDetail link(UserPrincipal p, UUID id, LinkRequest r) {
		RoleGuard.requireOrgAccess(p, PERM);
		MailMessage m = mineOr404(p, id);
		MailLinker.Match hit = null;
		if (r != null && r.type() != null && !r.type().isBlank()) {
			String type = r.type().toUpperCase(Locale.ROOT);
			if (!MailLinker.TYPES.contains(type) || r.id() == null) {
				throw ApiException.badRequest("Choose a record to link.");
			}
			if (!canOpen(p, type)) {
				throw ApiException.forbidden("Your role cannot open this kind of record.");
			}
			hit = linker.find(p.organizationId(), type, r.id());
			if (hit == null) {
				throw ApiException.notFound("Record not found.");
			}
		}
		String actor = users.findById(p.userId()).map(u -> u.getFullName()).orElse(p.email());
		linker.setLink(m, hit, true, actor);
		return detail(p, messages.save(m));
	}

	/** Records the person may link an email to, by name or email. */
	public List<RecordOption> records(UserPrincipal p, String q, List<String> only) {
		RoleGuard.requireOrgAccess(p, PERM);
		List<String> types = MailLinker.TYPES.stream().filter(t -> canOpen(p, t))
				.filter(t -> only == null || only.isEmpty() || only.contains(t)).toList();
		return linker.search(p.organizationId(), q, types).stream()
				.map(x -> new RecordOption(x.type(), x.id(), x.name(), x.email())).toList();
	}

	// ── helpers ──────────────────────────────────────────────────────────

	/** An email in the person's own mailbox, or in a team mailbox they are a member of. */
	private MailMessage mineOr404(UserPrincipal p, UUID id) {
		return access.message(p, id);
	}

	private Map<UUID, MailMailbox> boxes(UserPrincipal p) {
		Map<UUID, MailMailbox> out = new java.util.HashMap<>();
		mailboxes.findByOrganizationIdAndUserIdOrderByProviderAsc(p.organizationId(), p.userId()).forEach(b -> out.put(b.getId(), b));
		access.teamBoxes(p.organizationId(), p.userId()).forEach(b -> out.put(b.getId(), b));
		return out;
	}

	/** Names of the people these emails are assigned to or were closed by. */
	private Map<UUID, String> names(List<MailMessage> list) {
		java.util.Set<UUID> ids = new java.util.HashSet<>();
		for (MailMessage m : list) {
			if (m.getAssignedUserId() != null) {
				ids.add(m.getAssignedUserId());
			}
			if (m.getDoneByUserId() != null) {
				ids.add(m.getDoneByUserId());
			}
		}
		Map<UUID, String> out = new java.util.HashMap<>();
		if (!ids.isEmpty()) {
			users.findAllById(ids).forEach(u -> out.put(u.getId(), u.getFullName()));
		}
		return out;
	}

	private static TeamView teamView(MailMessage m, MailMailbox box, Map<UUID, String> names) {
		if (box == null || !box.isTeam()) {
			return null;
		}
		return new TeamView(box.getId(), box.getName(), m.getAssignedUserId(), names.get(m.getAssignedUserId()), m.isDone(),
				names.get(m.getDoneByUserId()), m.getDoneAt());
	}

	static boolean canOpen(UserPrincipal p, String type) {
		String perm = OPEN_PERM.get(type);
		return perm == null || RoleGuard.has(p, perm);
	}

	private static LinkView linkView(UserPrincipal p, MailMessage m) {
		if (m.getLinkId() == null) {
			return m.isLinkManual() ? new LinkView(null, null, null, null, true, false) : null;
		}
		return new LinkView(m.getLinkType(), m.getLinkId(), m.getLinkName(), m.getLinkEmail(), m.isLinkManual(),
				canOpen(p, m.getLinkType()));
	}

	private static MessageSummary summary(UserPrincipal p, MailMessage m, Map<UUID, MailMailbox> boxes, Map<UUID, String> names) {
		MailMailbox box = boxes.get(m.getMailboxId());
		return new MessageSummary(m.getId(), m.getFolder(), m.getFromName(), m.getFromEmail(),
				MailAddresses.lines(m.getToList()), m.getSubject(), m.getSnippet(), m.getSentAt(), m.isRead(),
				m.isHasAttachments(), linkView(p, m), box == null ? null : box.getAccountEmail(), teamView(m, box, names));
	}

	private MessageDetail detail(UserPrincipal p, MailMessage m) {
		MailMailbox box = mailboxes.findById(m.getMailboxId()).orElse(null);
		return new MessageDetail(m.getId(), m.getFolder(), m.getFromName(), m.getFromEmail(),
				MailAddresses.lines(m.getToList()), MailAddresses.lines(m.getCcList()), m.getSubject(),
				m.getBodyText() != null ? m.getBodyText() : m.getSnippet(), m.getSentAt(), m.isRead(),
				m.isHasAttachments(), linkView(p, m), box == null ? null : box.getAccountEmail(),
				box == null ? null : box.getProvider(), teamView(m, box, names(List.of(m))), m.getMailboxId(),
				m.getBodyHtml() == null || m.getBodyHtml().isEmpty() ? null : m.getBodyHtml(),
				MailHtml.hasRemoteImages(m.getBodyHtml()));
	}
}
