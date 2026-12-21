package com.crm.crm_backend.mail.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Inbox (phase 1) request and response shapes. Tokens never leave the server. */
public final class MailDtos {

	private MailDtos() {
	}

	/** One email service (Google or Microsoft) as it stands for the signed-in person. */
	public record ProviderStatus(String provider, boolean available, boolean accountConnected, boolean mailConnected,
			boolean needsReconnect, String accountEmail, boolean canSend) {
	}

	/** {@code team}: a shared team mailbox; {@code name} is its name ("Front desk"), null for a personal one. */
	public record MailboxStatus(UUID id, String provider, String email, String syncStatus, Instant lastSyncedAt,
			String error, boolean canSend, boolean team, String name, long unread, long assignedToMe,
			boolean needsReconnect, List<PersonView> members) {
	}

	/**
	 * {@code mailboxes}: the person's own. {@code teamMailboxes}: shared ones they are a member of.
	 * {@code canManageTeam}: owner or admin (may add team mailboxes and choose members).
	 */
	public record InboxStatus(List<ProviderStatus> providers, List<MailboxStatus> mailboxes, long unread,
			List<MailboxStatus> teamMailboxes, boolean canManageTeam) {
	}

	/** Counts for the top bar and the dashboard. {@code connected}: the person has any mailbox (own or team). */
	public record InboxCounts(long unread, long teamUnread, long assignedToMe, boolean connected) {
	}

	public record PersonView(UUID id, String name, String email) {
	}

	/** A team mailbox as owners and admins manage it. */
	public record TeamMailboxView(UUID id, String name, String email, String provider, boolean connected,
			String error, String syncStatus, Instant lastSyncedAt, List<PersonView> members) {
	}

	public record TeamAdminView(List<TeamMailboxView> mailboxes, List<PersonView> people, boolean googleAvailable,
			boolean microsoftAvailable) {
	}

	public record TeamMailboxRequest(String name, List<UUID> memberIds) {
	}

	/** {@code userId} null: nobody (unassign). */
	public record AssignRequest(UUID userId) {
	}

	public record DoneRequest(boolean done) {
	}

	/** Team mailbox handling shown on an email. Null for personal mail. */
	public record TeamView(UUID mailboxId, String mailboxName, UUID assignedId, String assignedName, boolean done,
			String doneByName, Instant doneAt) {
	}

	public record LinkView(String type, UUID id, String name, String email, boolean manual, boolean canOpen) {
	}

	public record MessageSummary(UUID id, String folder, String fromName, String fromEmail, List<String> to,
			String subject, String snippet, Instant sentAt, boolean read, boolean hasAttachments, LinkView link,
			String mailbox, TeamView team) {
	}

	public record MessageDetail(UUID id, String folder, String fromName, String fromEmail, List<String> to,
			List<String> cc, String subject, String body, Instant sentAt, boolean read, boolean hasAttachments,
			LinkView link, String mailbox, String provider, TeamView team, UUID mailboxId, String bodyHtml,
			boolean remoteImages) {
	}

	public record MessagePage(List<MessageSummary> items, long total, int page, int size) {
	}

	public record SyncResponse(int added, int linked, List<String> errors, InboxStatus status) {
	}

	public record ReadRequest(boolean read) {
	}

	/** {@code type} null clears the link (and stops automatic linking for this email). */
	public record LinkRequest(String type, UUID id) {
	}

	public record RecordOption(String type, UUID id, String name, String email) {
	}

	/** Phase 2: a new email, reply, reply all or forward. Files come as separate multipart parts. */
	public record SendRequest(String mode, UUID mailboxId, UUID replyToId, List<String> to, List<String> cc,
			String subject, String body, boolean patientAgreed) {
	}

	public record SendResponse(String mailbox, int recipients) {
	}

	public record RecipientsRequest(List<String> to, List<String> cc) {
	}

	public record PatientRecipientView(UUID id, String name, String email, boolean consentEmail, boolean doNotContact) {
	}

	public record AttachmentView(String key, String name, String contentType, long size) {
	}
}
