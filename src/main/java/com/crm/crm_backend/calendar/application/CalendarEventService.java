package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.calendar.api.CalendarDtos.Attendee;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventDetail;
import com.crm.crm_backend.calendar.api.CalendarDtos.EventSummary;
import com.crm.crm_backend.calendar.api.CalendarDtos.SyncSummary;
import com.crm.crm_backend.calendar.domain.CalCalendar;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventAttendeeRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.calendar.infrastructure.CalMeetingNoteRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Reads the signed-in person's own Google events for the calendar views, and runs "Sync now".
 * Nobody can read another person's events here.
 */
@Service
public class CalendarEventService {

	private static final Duration MAX_RANGE = Duration.ofDays(100);
	/** "Sync now" won't hit Google again for a calendar synced in the last few seconds. */
	private static final Duration MIN_GAP = Duration.ofSeconds(10);

	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final CalEventRepository events;
	private final CalEventAttendeeRepository attendees;
	private final GoogleSyncService sync;
	private final MeetingLinkService links;
	private final CalMeetingNoteRepository notes;

	public CalendarEventService(CalConnectionRepository connections, CalCalendarRepository calendars,
			CalEventRepository events, CalEventAttendeeRepository attendees, GoogleSyncService sync, MeetingLinkService links,
			CalMeetingNoteRepository notes) {
		this.notes = notes;
		this.links = links;
		this.connections = connections;
		this.calendars = calendars;
		this.events = events;
		this.attendees = attendees;
		this.sync = sync;
	}

	@Transactional(readOnly = true)
	public List<EventSummary> list(UserPrincipal p, Instant from, Instant to) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		if (from == null || to == null || !to.isAfter(from)) {
			throw ApiException.badRequest("Give a date range: from must be before to.");
		}
		if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
			throw ApiException.badRequest("Ask for at most 100 days at a time.");
		}
		Map<UUID, CalCalendar> shown = new HashMap<>();
		Map<UUID, String> providers = new HashMap<>();
		List<CalEvent> rows = new ArrayList<>();
		for (CalConnection c : connections.findByOrganizationIdAndUserId(p.organizationId(), p.userId())) {
			Map<UUID, CalCalendar> mine = calendars.findByConnectionIdAndShownTrue(c.getId()).stream()
					.collect(Collectors.toMap(CalCalendar::getId, Function.identity()));
			if (mine.isEmpty()) {
				continue;
			}
			shown.putAll(mine);
			providers.put(c.getId(), c.getProvider());
			rows.addAll(events.findInRange(p.organizationId(), c.getId(), mine.keySet(), from, to));
		}
		if (rows.isEmpty()) {
			return List.of();
		}
		Map<UUID, Long> guestCounts = new HashMap<>();
		attendees.findByEventIdIn(rows.stream().map(CalEvent::getId).toList())
				.forEach(a -> guestCounts.merge(a.getEventId(), 1L, Long::sum));
		Map<UUID, String> notes = notesStatus(rows);
		return dedupe(rows, shown).stream()
				.map(e -> summary(e, shown.get(e.getCalendarId()), guestCounts.getOrDefault(e.getId(), 0L).intValue(),
						links.titleFor(p, e), !e.hasCrmLink() || links.canSee(p, e), providers.get(e.getConnectionId()),
						notes.get(e.getId())))
				.toList();
	}

	@Transactional(readOnly = true)
	public EventDetail get(UserPrincipal p, UUID id) {
		return detail(p, id);
	}

	/** The person's own event with its guests (also returned after a meeting is saved). */
	@Transactional(readOnly = true)
	public EventDetail detail(UserPrincipal p, UUID id) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalEvent e = events.findById(id).filter(x -> p.organizationId().equals(x.getOrganizationId()))
				.orElseThrow(() -> ApiException.notFound("Event not found."));
		CalConnection c = connections.findById(e.getConnectionId())
				.filter(x -> p.userId().equals(x.getUserId()) && p.organizationId().equals(x.getOrganizationId()))
				.orElseThrow(() -> ApiException.notFound("Event not found."));
		CalCalendar cal = calendars.findById(e.getCalendarId()).filter(CalCalendar::isShown)
				.orElseThrow(() -> ApiException.notFound("Event not found."));
		List<Attendee> guests = attendees.findByEventIdOrderByOrganizerDescDisplayNameAsc(e.getId()).stream()
				.filter(a -> !a.isResource())
				.map(a -> new Attendee(a.getEmail(), a.getDisplayName(), a.getResponseStatus(), a.isOptional(), a.isOrganizer(), a.isSelf()))
				.toList();
		boolean seeLinks = !e.hasCrmLink() || links.canSee(p, e);
		String description = seeLinks && e.getPrivateTitle() != null ? e.getPrivateDescription() : plainText(e.getDescription());
		if (e.getZoomUrl() != null) {
			// The Zoom block Utessa added is shown as the Join button, not as text (and is added again on save).
			description = ZoomLinks.strip(description);
		}
		String noteStatus = notes.findByEventId(e.getId()).map(n -> n.getStatus()).orElse(null);
		return new EventDetail(summary(e, cal, guests.size(), links.titleFor(p, e), seeLinks, c.getProvider(), noteStatus),
				description, guests, links.view(p, e));
	}

	/**
	 * Syncs the person's shown calendars now. {@code maxAgeSeconds} > 0 skips calendars synced more recently
	 * (used when the Calendar page opens).
	 */
	public SyncSummary syncNow(UserPrincipal p, long maxAgeSeconds) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalConnection c = mine(p);
		if (c == null) {
			throw ApiException.conflict("Connect your Google account first.");
		}
		if (!c.isConnected()) {
			throw ApiException.conflict(GoogleTokens.RECONNECT_MESSAGE);
		}
		Instant now = Instant.now();
		Duration age = Duration.ofSeconds(Math.max(0, maxAgeSeconds));
		int count = 0;
		int changed = 0;
		int removed = 0;
		int failed = 0;
		List<String> errors = new ArrayList<>();
		for (CalCalendar cal : calendars.findByConnectionIdAndShownTrue(c.getId())) {
			Instant last = cal.getLastSyncedAt();
			Duration gap = age.compareTo(MIN_GAP) > 0 ? age : MIN_GAP;
			if (last != null && last.plus(gap).isAfter(now) && cal.getLastSyncError() == null) {
				continue;
			}
			var o = sync.syncCalendar(cal.getId());
			if (o.skipped()) {
				continue;
			}
			count++;
			changed += o.changed();
			removed += o.removed();
			if (!o.ok()) {
				failed++;
				errors.add(cal.getName() + ": " + o.error());
			}
		}
		Instant lastSynced = calendars.findByConnectionIdAndShownTrue(c.getId()).stream()
				.map(CalCalendar::getLastSyncedAt).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
		return new SyncSummary(count, changed, removed, failed, errors, lastSynced);
	}

	/**
	 * The same meeting can sit in two of the person's calendars (for example their own and a shared team
	 * calendar). Show it once, preferring the copy in the primary calendar, then the organizer's.
	 */
	static List<CalEvent> dedupe(List<CalEvent> rows, Map<UUID, CalCalendar> shown) {
		Map<String, CalEvent> byKey = new LinkedHashMap<>();
		List<CalEvent> out = new ArrayList<>();
		for (CalEvent e : rows) {
			if (e.getIcalUid() == null) {
				out.add(e);
				continue;
			}
			String key = e.getIcalUid() + "|" + e.getStartsAt();
			CalEvent current = byKey.get(key);
			if (current == null || rank(e, shown) < rank(current, shown)) {
				byKey.put(key, e);
			}
		}
		out.addAll(byKey.values());
		out.sort(Comparator.comparing(CalEvent::getStartsAt).thenComparing(CalEvent::getEndsAt));
		return out;
	}

	private static int rank(CalEvent e, Map<UUID, CalCalendar> shown) {
		CalCalendar cal = shown.get(e.getCalendarId());
		if (cal != null && cal.isPrimary()) {
			return 0;
		}
		return e.isOrganizerSelf() ? 1 : 2;
	}

	/** Google's rules: the calendar must be writable, and the copy must be the organizer's (or guests may modify). */
	public static boolean canEdit(CalEvent e, CalCalendar cal) {
		return cal != null && ("owner".equals(cal.getAccessRole()) || "writer".equals(cal.getAccessRole()))
				&& (e.isOrganizerSelf() || e.isGuestsCanModify()) && !"cancelled".equals(e.getStatus());
	}

	/** {@code title}: what this person sees; {@code mayChange}: false when the meeting is linked to records they can't open. */
	static EventSummary summary(CalEvent e, CalCalendar cal, int guests, String title, boolean mayChange, String provider,
			String aiNotesStatus) {
		boolean privateEvent = "private".equals(e.getVisibility()) || "confidential".equals(e.getVisibility());
		boolean hidden = e.getTitle() == null && privateEvent;
		return new EventSummary(e.getId(), e.getCalendarId(), cal == null ? null : cal.getName(),
				cal == null ? null : cal.getColor(), title, e.getStartsAt(), e.getEndsAt(), e.isAllDay(),
				e.getStartDate(), e.getEndDate(), e.getTimeZone(), e.getLocation(), e.joinUrl(), e.getStatus(),
				e.getMyResponse(), e.getOrganizerName(), e.getOrganizerEmail(), e.isOrganizerSelf(), guests,
				e.getRecurringEventId() != null || e.getRecurrence() != null, !"transparent".equals(e.getTransparency()),
				privateEvent || hidden, e.getHtmlLink(), mayChange && canEdit(e, cal), e.getWriteStatus(), e.getWriteError(),
				e.getMeetStatus(), e.getReminderMinutes(), e.getOrigin(), e.hasCrmLink(), e.getMeetingKind(), e.getProjectId(),
				provider == null ? CalConnection.PROVIDER_GOOGLE : provider, e.isAiNotesWanted(), aiNotesStatus, video(e, provider));
	}

	/** MEET, TEAMS, ZOOM or null: the video call people join. */
	static String video(CalEvent e, String provider) {
		if (e.getMeetUrl() != null || CalEvent.MEET_PENDING.equals(e.getMeetStatus())) {
			return CalConnection.PROVIDER_MICROSOFT.equals(provider) ? "TEAMS" : "MEET";
		}
		return e.getZoomUrl() != null ? "ZOOM" : null;
	}

	/** Google descriptions may hold simple HTML; the views show plain text only. */
	public static String plainText(String html) {
		if (html == null || html.isBlank()) {
			return null;
		}
		String text = html.replaceAll("(?i)<br\\s*/?>", "\n")
				.replaceAll("(?i)</(p|div|li|h[1-6])>", "\n")
				.replaceAll("(?i)<li[^>]*>", "• ")
				.replaceAll("<[^>]+>", "");
		text = HtmlUtils.htmlUnescape(text).replace('\u00a0', ' ');
		return text.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").trim();
	}

	private Map<UUID, String> notesStatus(List<CalEvent> rows) {
		Map<UUID, String> out = new HashMap<>();
		List<UUID> ids = rows.stream().filter(CalEvent::isAiNotesWanted).map(CalEvent::getId).toList();
		if (!ids.isEmpty()) {
			notes.findByEventIdIn(ids).forEach(n -> out.put(n.getEventId(), n.getStatus()));
		}
		return out;
	}

	private CalConnection mine(UserPrincipal p) {
		return connections.findByOrganizationIdAndUserIdAndProvider(p.organizationId(), p.userId(), CalConnection.PROVIDER_GOOGLE)
				.orElse(null);
	}
}
