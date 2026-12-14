package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.calendar.api.CalendarDtos.AttendeeInput;
import com.crm.crm_backend.calendar.api.CalendarDtos.CalendarAlert;
import com.crm.crm_backend.calendar.api.CalendarDtos.TeamMeeting;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.domain.CalEventAttendee;
import com.crm.crm_backend.calendar.infrastructure.CalCalendarRepository;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventAttendeeRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.calendar.infrastructure.CalMeetingNoteRepository;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.projects.application.PmAccess;
import com.crm.crm_backend.projects.application.PmSupport;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Internal team meetings (phase 6): the rules for each meeting kind, the Team meetings list (organizer and practice
 * attendees only), project meetings, and "starts soon" reminders for the bell.
 *
 * <p>A practice member is found by their Utessa login email or the email of a calendar account they connected.
 * Kinds are kept on the organizer's copy of the meeting, so attendees see it through their email on that copy.</p>
 */
@Service
public class TeamMeetingService {

	public static final Set<String> KINDS = Set.of(CalEvent.KIND_TEAM, CalEvent.KIND_ONE_TO_ONE, CalEvent.KIND_MANAGEMENT,
			CalEvent.KIND_PROVIDER, CalEvent.KIND_PROJECT);
	/** Kinds where every guest must be a practice member. Provider meetings may include people from outside. */
	static final Set<String> MEMBERS_ONLY = Set.of(CalEvent.KIND_TEAM, CalEvent.KIND_ONE_TO_ONE, CalEvent.KIND_MANAGEMENT,
			CalEvent.KIND_PROJECT);
	/** Roles that may call a management meeting. */
	static final Set<String> MANAGEMENT_ROLES = Set.of("OWNER", "ADMIN", "MANAGER");

	/** The bell shows a meeting from 10 minutes before it starts until 5 minutes after. */
	static final Duration REMIND_BEFORE = Duration.ofMinutes(10);
	static final Duration REMIND_AFTER = Duration.ofMinutes(5);
	private static final Duration MAX_RANGE = Duration.ofDays(400);

	private final CalEventRepository events;
	private final CalEventAttendeeRepository attendees;
	private final CalConnectionRepository connections;
	private final CalCalendarRepository calendars;
	private final MembershipRepository memberships;
	private final UserRepository users;
	private final PmProjectRepository projects;
	private final PmAccess pmAccess;
	private final PmSupport pmSupport;
	private final MeetingLinkService links;
	private final CalMeetingNoteRepository meetingNotes;

	public TeamMeetingService(CalEventRepository events, CalEventAttendeeRepository attendees,
			CalConnectionRepository connections, CalCalendarRepository calendars, MembershipRepository memberships,
			UserRepository users, PmProjectRepository projects, PmAccess pmAccess, PmSupport pmSupport,
			MeetingLinkService links, CalMeetingNoteRepository meetingNotes) {
		this.meetingNotes = meetingNotes;
		this.events = events;
		this.attendees = attendees;
		this.connections = connections;
		this.calendars = calendars;
		this.memberships = memberships;
		this.users = users;
		this.projects = projects;
		this.pmAccess = pmAccess;
		this.pmSupport = pmSupport;
		this.links = links;
	}

	/** A checked kind and project for a meeting. Both null for a general meeting. */
	public record Kind(String kind, UUID projectId) {
		static final Kind NONE = new Kind(null, null);
	}

	/**
	 * Checks a meeting's kind against its guests and links. {@code current} is the meeting being changed (null when
	 * new): an unchanged project is not checked again, so a lead who lost access can still move the time.
	 */
	@Transactional(readOnly = true)
	public Kind check(UserPrincipal p, String rawKind, UUID projectId, List<AttendeeInput> guests, boolean crmLinked,
			boolean repeating, CalEvent current) {
		String kind = rawKind == null || rawKind.isBlank() || "GENERAL".equalsIgnoreCase(rawKind) ? null
				: rawKind.strip().toUpperCase(Locale.ROOT);
		if (kind == null) {
			if (projectId != null) {
				throw ApiException.badRequest("Only project meetings belong to a project. Choose \"Project meeting\".");
			}
			return Kind.NONE;
		}
		if (!KINDS.contains(kind)) {
			throw ApiException.badRequest("Choose a meeting type: team, one-to-one, management, provider or project.");
		}
		if (crmLinked) {
			throw ApiException.badRequest("Team meetings can't be linked to patient records. Make a general meeting from the record instead.");
		}
		boolean kindChanged = current == null || !kind.equals(current.getMeetingKind());
		if (CalEvent.KIND_MANAGEMENT.equals(kind) && kindChanged && !MANAGEMENT_ROLES.contains(p.role())) {
			throw ApiException.forbidden("Only owners, admins and managers can set up management meetings.");
		}
		if (CalEvent.KIND_ONE_TO_ONE.equals(kind)) {
			if (guests.size() != 1) {
				throw ApiException.badRequest("A one-to-one meeting has exactly one other person. Add one team member.");
			}
		}
		PmProject project = null;
		if (CalEvent.KIND_PROJECT.equals(kind)) {
			if (projectId == null) {
				throw ApiException.badRequest("Choose the project this meeting is for.");
			}
			boolean sameProject = current != null && projectId.equals(current.getProjectId());
			if (!sameProject) {
				project = requireProject(p, projectId);
			} else {
				project = projects.findByIdAndOrganizationId(projectId, p.organizationId()).orElse(null);
			}
		} else if (projectId != null) {
			throw ApiException.badRequest("Only project meetings belong to a project.");
		}
		if (MEMBERS_ONLY.contains(kind) && !guests.isEmpty()) {
			Map<String, UUID> members = memberEmails(p.organizationId());
			for (AttendeeInput g : guests) {
				UUID who = members.get(g.email().toLowerCase(Locale.ROOT));
				if (who == null) {
					throw ApiException.badRequest("“" + g.email() + "” is not in your practice. " + label(kind)
							+ "s are for practice members only. Use a provider meeting or a general meeting to invite people from outside.");
				}
				if (project != null && !pmAccess.canSee(who, project)) {
					throw ApiException.badRequest("“" + g.email() + "” can't see this project. Add them to the project first.");
				}
			}
		}
		return new Kind(kind, CalEvent.KIND_PROJECT.equals(kind) ? projectId : null);
	}

	/** The project, if the person may use Projects and see it. */
	private PmProject requireProject(UserPrincipal p, UUID projectId) {
		if (!pmSupport.moduleOn(p.organizationId(), BillingModule.PROJECTS) || !RoleGuard.has(p, PmSupport.USE)) {
			throw ApiException.forbidden("Project meetings need access to Projects.");
		}
		return pmAccess.project(p, projectId);
	}

	public static String label(String kind) {
		if (kind == null) {
			return "Meeting";
		}
		return switch (kind) {
			case CalEvent.KIND_TEAM -> "Team meeting";
			case CalEvent.KIND_ONE_TO_ONE -> "One-to-one";
			case CalEvent.KIND_MANAGEMENT -> "Management meeting";
			case CalEvent.KIND_PROVIDER -> "Provider meeting";
			case CalEvent.KIND_PROJECT -> "Project meeting";
			default -> "Meeting";
		};
	}

	/* ── Lists ───────────────────────────────────────────────────────── */

	/**
	 * Team meetings the person organized or is invited to (by email), overlapping [from, to). {@code kind} filters by
	 * kind (null = all). With {@code projectId}, every meeting of that project the person can see the project for.
	 */
	@Transactional(readOnly = true)
	public List<TeamMeeting> list(UserPrincipal p, String kind, UUID projectId, Instant from, Instant to) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		if (from == null || to == null || !to.isAfter(from)) {
			throw ApiException.badRequest("Give a date range: from must be before to.");
		}
		if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
			throw ApiException.badRequest("Ask for at most 400 days at a time.");
		}
		String k = kind == null || kind.isBlank() || "ALL".equalsIgnoreCase(kind) ? null : kind.strip().toUpperCase(Locale.ROOT);
		if (k != null && !KINDS.contains(k)) {
			throw ApiException.badRequest("Unknown meeting type.");
		}
		List<CalEvent> rows;
		if (projectId != null) {
			requireProject(p, projectId);
			rows = events.findProjectMeetings(p.organizationId(), projectId, from, to);
		} else {
			Set<String> mine = myEmails(p);
			rows = events.findTeamMeetingsFor(p.organizationId(), p.userId(), mine, from, to);
		}
		if (k != null) {
			rows = rows.stream().filter(e -> k.equals(e.getMeetingKind())).toList();
		}
		return views(p, rows);
	}

	private List<TeamMeeting> views(UserPrincipal p, List<CalEvent> rows) {
		if (rows.isEmpty()) {
			return List.of();
		}
		Map<UUID, Integer> guestCounts = new HashMap<>();
		attendees.findByEventIdIn(rows.stream().map(CalEvent::getId).toList()).stream()
				.filter(a -> !a.isSelf() && !a.isResource())
				.forEach(a -> guestCounts.merge(a.getEventId(), 1, Integer::sum));
		Set<UUID> projectIds = new HashSet<>();
		rows.forEach(e -> {
			if (e.getProjectId() != null) {
				projectIds.add(e.getProjectId());
			}
		});
		Map<UUID, String> projectNames = new HashMap<>();
		if (!projectIds.isEmpty()) {
			projects.findAllById(projectIds).forEach(pr -> projectNames.put(pr.getId(), pr.getName()));
		}
		Map<UUID, String> providers = new HashMap<>();
		for (UUID connId : rows.stream().map(CalEvent::getConnectionId).distinct().toList()) {
			connections.findById(connId).ifPresent(c -> providers.put(c.getId(), c.getProvider()));
		}
		Map<UUID, String> organizerNames = names(rows.stream().map(CalEvent::getCreatedByUserId).toList());
		Map<UUID, String> notes = new HashMap<>();
		meetingNotes.findByEventIdIn(rows.stream().map(CalEvent::getId).toList())
				.forEach(n -> notes.put(n.getEventId(), n.getStatus()));
		List<TeamMeeting> out = new ArrayList<>();
		for (CalEvent e : rows) {
			String organizer = organizerNames.getOrDefault(e.getCreatedByUserId(),
					e.getOrganizerName() != null ? e.getOrganizerName() : e.getOrganizerEmail());
			out.add(new TeamMeeting(e.getId(), links.titleFor(p, e), e.getMeetingKind(), e.getProjectId(),
					projectNames.get(e.getProjectId()), e.getStartsAt(), e.getEndsAt(), e.isAllDay(), e.getStartDate(),
					e.joinUrl(), providers.getOrDefault(e.getConnectionId(), CalConnection.PROVIDER_GOOGLE), organizer,
					p.userId().equals(e.getCreatedByUserId()), guestCounts.getOrDefault(e.getId(), 0), e.getStatus(),
					e.getWriteStatus(), notes.get(e.getId())));
		}
		out.sort(Comparator.comparing(TeamMeeting::startsAt));
		return out;
	}

	/* ── Reminders ───────────────────────────────────────────────────── */

	/**
	 * "Starts in 10 min · Join" for the bell: meetings in the person's own shown calendars (any provider) and team
	 * meetings they are invited to by email, starting within 10 minutes or started in the last 5. Never anyone else's.
	 */
	@Transactional(readOnly = true)
	public List<CalendarAlert> reminders(UserPrincipal p) {
		Instant now = Instant.now();
		Instant from = now.minus(REMIND_AFTER);
		Instant to = now.plus(REMIND_BEFORE);
		Map<String, CalendarAlert> out = new LinkedHashMap<>();
		Set<String> seenKeys = new HashSet<>();
		for (CalConnection c : connections.findByOrganizationIdAndUserId(p.organizationId(), p.userId())) {
			if (!c.isConnected()) {
				continue;
			}
			Set<UUID> shown = new HashSet<>();
			calendars.findByConnectionIdAndShownTrue(c.getId()).forEach(cal -> shown.add(cal.getId()));
			if (shown.isEmpty()) {
				continue;
			}
			for (CalEvent e : events.findStartingBetween(p.organizationId(), c.getId(), shown, from, to)) {
				if ("declined".equals(e.getMyResponse()) || "cancelled".equals(e.getStatus())) {
					continue;
				}
				if (seenKeys.add(key(e))) {
					out.put("start-" + e.getId(), reminder(p, e, now, "/app/calendar?event=" + e.getId()));
				}
			}
		}
		Set<String> mine = myEmails(p);
		for (CalEvent e : events.findTeamMeetingsFor(p.organizationId(), p.userId(), mine, from, to)) {
			if (e.isAllDay() || e.getStartsAt().isBefore(from) || e.getStartsAt().isAfter(to) || "cancelled".equals(e.getStatus())) {
				continue;
			}
			if (declinedBy(e, mine)) {
				continue;
			}
			if (seenKeys.add(key(e))) {
				out.put("start-" + e.getId(), reminder(p, e, now, "/app/calendar?meetings=1"));
			}
		}
		return new ArrayList<>(out.values());
	}

	private CalendarAlert reminder(UserPrincipal p, CalEvent e, Instant now, String link) {
		long mins = Duration.between(now, e.getStartsAt()).toMinutes();
		String when = mins > 0 ? "Starts in " + mins + " min" : mins == 0 ? "Starting now" : "Started " + (-mins) + " min ago";
		String title = links.titleFor(p, e);
		return new CalendarAlert("start-" + e.getId(), "STARTING", title == null || title.isBlank() ? "Meeting" : title,
				when + (e.joinUrl() != null ? " · Join" : ""), link, e.getStartsAt(), e.joinUrl());
	}

	/** The same meeting seen from the organizer's copy and the person's own copy is one reminder. */
	private static String key(CalEvent e) {
		return (e.getIcalUid() != null ? e.getIcalUid() : e.getProviderEventId()) + "|" + e.getStartsAt();
	}

	private boolean declinedBy(CalEvent e, Set<String> emails) {
		for (CalEventAttendee a : attendees.findByEventIdOrderByOrganizerDescDisplayNameAsc(e.getId())) {
			if (a.getEmail() != null && emails.contains(a.getEmail().toLowerCase(Locale.ROOT))) {
				return "declined".equals(a.getResponseStatus());
			}
		}
		return false;
	}

	/* ── People ──────────────────────────────────────────────────────── */

	/** The person's login email and the emails of the calendar accounts they connected, lower case. */
	Set<String> myEmails(UserPrincipal p) {
		Set<String> out = new HashSet<>();
		if (p.email() != null) {
			out.add(p.email().toLowerCase(Locale.ROOT));
		}
		for (CalConnection c : connections.findByOrganizationIdAndUserId(p.organizationId(), p.userId())) {
			if (c.getAccountEmail() != null) {
				out.add(c.getAccountEmail().toLowerCase(Locale.ROOT));
			}
		}
		return out;
	}

	/** Every practice member by each of their emails (login and connected calendar accounts), lower case. */
	Map<String, UUID> memberEmails(UUID org) {
		Map<String, UUID> out = new HashMap<>();
		List<UUID> ids = memberships.findByOrganizationId(org).stream().map(Membership::getUserId).toList();
		for (User u : users.findAllById(ids)) {
			if (u.getEmail() != null) {
				out.put(u.getEmail().toLowerCase(Locale.ROOT), u.getId());
			}
		}
		Set<UUID> memberIds = new HashSet<>(ids);
		for (String provider : List.of(CalConnection.PROVIDER_GOOGLE, CalConnection.PROVIDER_MICROSOFT)) {
			for (CalConnection c : connections.findByOrganizationIdAndProvider(org, provider)) {
				if (c.getAccountEmail() != null && memberIds.contains(c.getUserId())) {
					out.putIfAbsent(c.getAccountEmail().toLowerCase(Locale.ROOT), c.getUserId());
				}
			}
		}
		return out;
	}

	private Map<UUID, String> names(List<UUID> ids) {
		List<UUID> clean = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
		Map<UUID, String> out = new HashMap<>();
		if (!clean.isEmpty()) {
			users.findAllById(clean).forEach(u -> out.put(u.getId(), u.getFullName()));
		}
		return out;
	}

	/** Used by the event views to show the kind on the person's own copy. */
	public static boolean isKind(String kind) {
		return kind != null && KINDS.contains(kind);
	}
}
