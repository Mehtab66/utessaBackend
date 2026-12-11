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

	public CalendarHealthService(CalConnectionRepository connections, CalCalendarRepository calendars,
			CalEventRepository events, CalSyncLogRepository syncLog) {
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.syncLog = syncLog;
	}

	@Transactional(readOnly = true)
	public List<CalendarAlert> alerts(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		if (c == null) {
			return List.of();
		}
		List<CalendarAlert> out = new ArrayList<>();
		if (CalConnection.NEEDS_RECONNECT.equals(c.getStatus())) {
			out.add(new CalendarAlert("reconnect-" + c.getId(), "RECONNECT", "Google Calendar needs reconnecting",
					"Utessa can't reach your Google calendars until you connect again.", "/app/profile", c.getUpdatedAt()));
		}
		for (CalEvent e : events.findFailedWrites(p.organizationId(), c.getId())) {
			if (out.size() >= MAX_ALERTS) {
				break;
			}
			String title = e.getTitle() == null || e.getTitle().isBlank() ? "A meeting" : "“" + e.getTitle() + "”";
			out.add(new CalendarAlert("write-" + e.getId(), "NOT_SAVED", title + " was not saved to Google",
					"Open it and choose Retry.", "/app/calendar?event=" + e.getId(), e.getUpdatedAt()));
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
