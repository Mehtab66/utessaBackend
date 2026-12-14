package com.crm.crm_backend.calendar.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarAlert;
import com.crm.crm_backend.calendar.api.CalendarDtos.SyncLogEntry;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.calendar.infrastructure.CalMeetingNoteRepository;
import com.crm.crm_backend.calendar.domain.CalMeetingNote;
import com.crm.crm_backend.calendar.infrastructure.CalSyncLogRepository;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * The person's own Google sync health: bell alerts (reconnect needed, meetings not saved to Google) and the
 * Sync history list. Only the signed-in person's own connection is ever read.
 */
@Service
public class CalendarHealthService {

	private static final int MAX_ALERTS = 10;

	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final CalSyncLogRepository syncLog;

	private final TeamMeetingService teamMeetings;
	private final CalMeetingNoteRepository notes;

	public CalendarHealthService(CalConnectionRepository connections, CalCalendarRepository calendars,
			CalEventRepository events, CalSyncLogRepository syncLog, TeamMeetingService teamMeetings,
			CalMeetingNoteRepository notes) {
		this.teamMeetings = teamMeetings;
		this.notes = notes;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.syncLog = syncLog;
	}

	@Transactional(readOnly = true)
	public List<CalendarAlert> alerts(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		// Meetings starting soon come first (phase 6): "Starts in 10 min · Join".
		List<CalendarAlert> out = new ArrayList<>(teamMeetings.reminders(p));
		for (CalConnection c : connections.findByOrganizationIdAndUserId(p.organizationId(), p.userId())) {
			String name = CalConnection.PROVIDER_MICROSOFT.equals(c.getProvider()) ? "Outlook" : "Google";
			if (CalConnection.PROVIDER_ZOOM.equals(c.getProvider())) {
				if (CalConnection.NEEDS_RECONNECT.equals(c.getStatus())) {
					out.add(new CalendarAlert("reconnect-" + c.getId(), "RECONNECT", "Zoom needs reconnecting",
							"Utessa can't make or change Zoom meetings until you connect again.", "/app/profile", c.getUpdatedAt()));
				}
				continue;
			}
			if (CalConnection.NEEDS_RECONNECT.equals(c.getStatus())) {
				out.add(new CalendarAlert("reconnect-" + c.getId(), "RECONNECT", name + " Calendar needs reconnecting",
						"Utessa can't reach your " + name + " calendars until you connect again.", "/app/profile", c.getUpdatedAt()));
			}
			for (CalEvent e : events.findFailedWrites(p.organizationId(), c.getId())) {
				if (out.size() >= MAX_ALERTS) {
					break;
				}
				String title = e.getTitle() == null || e.getTitle().isBlank() ? "A meeting" : "“" + e.getTitle() + "”";
				out.add(new CalendarAlert("write-" + e.getId(), "NOT_SAVED", title + " was not saved to " + name,
						"Open it and choose Retry.", "/app/calendar?event=" + e.getId(), e.getUpdatedAt()));
			}
		}
		// AI notes waiting for the organizer's review (phase 7).
		for (CalMeetingNote n : notes.findDraftsFor(p.organizationId(), p.userId())) {
			if (out.size() >= MAX_ALERTS) {
				break;
			}
			String title = events.findById(n.getEventId()).map(CalEvent::getTitle).filter(t -> !t.isBlank())
					.map(t -> "“" + t + "”").orElse("A meeting");
			out.add(new CalendarAlert("notes-" + n.getId(), "AI_NOTES", "AI notes for " + title + " are ready",
					"Review and approve them before they are saved.", "/app/calendar?event=" + n.getEventId() + "&notes=1",
					n.getUpdatedAt()));
		}
		return out;
	}

	@Transactional(readOnly = true)
	public List<SyncLogEntry> syncHistory(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		if (c == null) {
			return List.of();
		}
		Map<UUID, String> names = new HashMap<>();
		for (CalCalendar cal : calendars.findByConnectionIdOrderByPrimaryDescNameAsc(c.getId())) {
			names.put(cal.getId(), cal.getName());
		}
		return syncLog.findTop50ByConnectionIdOrderByCreatedAtDesc(c.getId()).stream()
				.filter(l -> p.organizationId().equals(l.getOrganizationId()))
				.map(l -> new SyncLogEntry(l.getId(), l.getCreatedAt(),
						l.getCalendarId() == null ? null : names.getOrDefault(l.getCalendarId(), "Removed calendar"),
						l.getDirection(), l.getAction(), l.getResult(), l.getChanged(), l.getRemoved(), l.getError(), l.getDurationMs()))
				.toList();
	}

	private CalConnection mine(UserPrincipal p) {
		return connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), CalConnection.PROVIDER_GOOGLE)
				.orElse(null);
	}
}
