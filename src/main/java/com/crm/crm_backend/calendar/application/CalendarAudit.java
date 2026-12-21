package com.crm.crm_backend.calendar.application;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.calendar.domain.CalAuditEntry;
import com.crm.crm_backend.calendar.infrastructure.CalAuditRepository;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;

/** Writes the read-only calendar history (connects, disconnects, settings changes). */
@Component
public class CalendarAudit {

	public static final String CONNECTED = "GOOGLE_CONNECTED";
	public static final String DISCONNECTED = "GOOGLE_DISCONNECTED";
	public static final String NEEDS_RECONNECT = "GOOGLE_NEEDS_RECONNECT";
	public static final String REMOVED_WITH_MEMBER = "GOOGLE_REMOVED_WITH_MEMBER";
	public static final String SETTINGS_CHANGED = "SETTINGS_CHANGED";
	public static final String MS_CONNECTED = "MICROSOFT_CONNECTED";
	public static final String MS_DISCONNECTED = "MICROSOFT_DISCONNECTED";
	public static final String MS_NEEDS_RECONNECT = "MICROSOFT_NEEDS_RECONNECT";
	public static final String ZOOM_CONNECTED = "ZOOM_CONNECTED";
	public static final String ZOOM_DISCONNECTED = "ZOOM_DISCONNECTED";
	public static final String ZOOM_NEEDS_RECONNECT = "ZOOM_NEEDS_RECONNECT";
	public static final String ZOOM_REMOVED_IN_ZOOM = "ZOOM_REMOVED_IN_ZOOM";
	/** Meetings with guests outside the practice (counts only, never titles). */
	public static final String MEETING_CREATED = "MEETING_CREATED";
	public static final String MEETING_UPDATED = "MEETING_UPDATED";
	public static final String MEETING_CANCELLED = "MEETING_CANCELLED";
	/** Shared team mailboxes (Inbox phase 3). */
	public static final String TEAM_MAILBOX_CONNECTED = "TEAM_MAILBOX_CONNECTED";
	public static final String TEAM_MAILBOX_REMOVED = "TEAM_MAILBOX_REMOVED";
	public static final String TEAM_MAILBOX_MEMBERS = "TEAM_MAILBOX_MEMBERS";

	private final CalAuditRepository repo;
	private final UserRepository users;

	public CalendarAudit(CalAuditRepository repo, UserRepository users) {
		this.repo = repo;
		this.users = users;
	}

	/** {@code actorUserId} is null for things Google or the system did. */
	public void record(UUID orgId, UUID actorUserId, UUID subjectUserId, String action, String detail) {
		CalAuditEntry e = new CalAuditEntry();
		e.setOrganizationId(orgId);
		e.setActorUserId(actorUserId);
		e.setActorName(actorUserId == null ? null : users.findById(actorUserId).map(User::getFullName).orElse(null));
		e.setSubjectUserId(subjectUserId);
		e.setAction(action);
		e.setDetail(detail == null ? null : detail.length() > 500 ? detail.substring(0, 500) : detail);
		repo.save(e);
	}
}
