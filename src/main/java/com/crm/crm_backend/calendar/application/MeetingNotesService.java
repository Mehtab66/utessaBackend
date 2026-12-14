package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.calendar.api.CalendarDtos.ActionItem;
import com.crm.crm_backend.calendar.api.CalendarDtos.AiNotesApproved;
import com.crm.crm_backend.calendar.api.CalendarDtos.AiNotesRequest;
import com.crm.crm_backend.calendar.api.CalendarDtos.AiNotesView;
import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.domain.CalMeetingNote;
import com.crm.crm_backend.calendar.infrastructure.CalConnectionRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventAttendeeRepository;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.calendar.infrastructure.CalMeetingNoteRepository;
import com.crm.crm_backend.crm.application.CrmSupport;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.projects.api.PmDtos;
import com.crm.crm_backend.projects.application.PmAccess;
import com.crm.crm_backend.projects.application.PmSupport;
import com.crm.crm_backend.projects.infrastructure.PmProjectRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.workspace.api.WorkspaceDtos;
import com.crm.crm_backend.workspace.application.WorkspaceService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import jakarta.annotation.PostConstruct;

/**
 * AI meeting notes (phase 7). After a Google Meet meeting ends, Utessa reads Google's transcript (Meet REST API,
 * with the organizer's own token; no bot ever joins the call), asks Claude for a summary, decisions and action items,
 * and keeps them as a draft. Nothing is saved to a record and no task is made until the organizer approves.
 *
 * <p>Gates: the practice turned AI notes on with both BAAs confirmed (Google Workspace and the AI provider); the
 * organizer uses a Google Workspace account and allowed transcript access; patient meetings are left out unless the
 * practice allows them and the patient's consent to transcription is recorded on the meeting. Every transcript read
 * and AI run is written to the calendar history (counts only).</p>
 */
@Service
public class MeetingNotesService {

	private static final Logger log = LoggerFactory.getLogger(MeetingNotesService.class);
	private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules()
			.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
	private static final Pattern MEET_CODE = Pattern.compile("meet\\.google\\.com/([a-z]{3}-[a-z]{4}-[a-z]{3})");
	/** Google needs a little time after the call to finish the transcript. */
	static final Duration FIRST_CHECK_AFTER = Duration.ofMinutes(5);
	/** After this, a meeting without a transcript is given up on. */
	static final Duration GIVE_UP_AFTER = Duration.ofHours(24);
	/** An ended call with no transcript started at all: transcription was not turned on. */
	static final Duration NO_TRANSCRIPT_AFTER = Duration.ofHours(1);
	private static final int MAX_ENTRY_PAGES = 60;

	public static final String DEST_CRM = "CRM";
	public static final String DEST_PROJECT = "PROJECT";
	public static final String DEST_WORKSPACE = "WORKSPACE";

	public static final String TRANSCRIPT_READ = "TRANSCRIPT_READ";
	public static final String AI_NOTES_MADE = "AI_NOTES_MADE";
	public static final String AI_NOTES_APPROVED = "AI_NOTES_APPROVED";
	public static final String AI_NOTES_DISCARDED = "AI_NOTES_DISCARDED";
	public static final String TRANSCRIPT_CONSENT = "TRANSCRIPT_CONSENT";

	private final CalEventRepository events;
	private final CalEventAttendeeRepository attendees;
	private final CalMeetingNoteRepository notes;
	private final CalConnectionRepository connections;
	private final GoogleTokens tokens;
	private final CalendarSettingsService settings;
	private final MeetingSummarizer summarizer;
	private final CalendarAudit audit;
	private final MeetingLinkService links;
	private final TeamMeetingService teamMeetings;
	private final GoogleMeetingService meetings;
	private final CrmSupport crm;
	private final com.crm.crm_backend.crm.application.TaskService crmTasks;
	private final com.crm.crm_backend.projects.application.TaskService pmTasks;
	private final PmAccess pmAccess;
	private final PmProjectRepository projects;
	private final WorkspaceService workspace;
	private final MembershipRepository memberships;
	private final UserRepository users;
	private final TransactionTemplate tx;

	public MeetingNotesService(CalEventRepository events, CalEventAttendeeRepository attendees,
			CalMeetingNoteRepository notes, CalConnectionRepository connections, GoogleTokens tokens,
			CalendarSettingsService settings, MeetingSummarizer summarizer, CalendarAudit audit, MeetingLinkService links,
			TeamMeetingService teamMeetings, GoogleMeetingService meetings, CrmSupport crm,
			com.crm.crm_backend.crm.application.TaskService crmTasks,
			com.crm.crm_backend.projects.application.TaskService pmTasks, PmAccess pmAccess, PmProjectRepository projects,
			WorkspaceService workspace, MembershipRepository memberships, UserRepository users,
			PlatformTransactionManager txManager) {
		this.events = events;
		this.attendees = attendees;
		this.notes = notes;
		this.connections = connections;
		this.tokens = tokens;
		this.settings = settings;
		this.summarizer = summarizer;
		this.audit = audit;
		this.links = links;
		this.teamMeetings = teamMeetings;
		this.meetings = meetings;
		this.crm = crm;
		this.crmTasks = crmTasks;
		this.pmTasks = pmTasks;
		this.pmAccess = pmAccess;
		this.projects = projects;
		this.workspace = workspace;
		this.memberships = memberships;
		this.users = users;
		this.tx = new TransactionTemplate(txManager);
	}

	/** Checks "AI notes" whenever a meeting is saved (the meeting service calls back here). */
	@PostConstruct
	void register() {
		meetings.setAiNotesRule(this::applyRule);
	}

	/* ── Asking for AI notes on a meeting ───────────────────────────── */

	void applyRule(UserPrincipal p, CalConnection c, CalEvent e, com.crm.crm_backend.calendar.api.CalendarDtos.MeetingRequest r,
			boolean crmLinked) {
		if (r.aiNotes() == null) {
			return;
		}
		if (!r.aiNotes()) {
			e.setAiNotesWanted(false);
			return;
		}
		CalendarSettingsService.AiRules rules = settings.aiRules(p.organizationId());
		if (!rules.active()) {
			throw ApiException.badRequest("AI meeting notes are not turned on for your practice.");
		}
		if (!CalConnection.PROVIDER_GOOGLE.equals(c.getProvider())) {
			throw ApiException.badRequest("AI meeting notes work with Google Meet only.");
		}
		if (!r.meet()) {
			throw ApiException.badRequest("AI notes need a Google Meet video call. Turn on Google Meet for this meeting.");
		}
		if (c.getHostedDomain() == null) {
			throw ApiException.badRequest("AI notes need a Google Workspace account. Personal Google accounts have no Meet transcripts.");
		}
		if (c.getScopes() == null || !c.getScopes().contains(GoogleClient.SCOPE_MEET_READ)) {
			throw ApiException.badRequest("Allow Utessa to read your Meet transcripts first (My profile → Google account → AI meeting notes).");
		}
		if (crmLinked) {
			if (!rules.patientMeetings()) {
				throw ApiException.badRequest("Your practice does not allow AI notes for patient meetings.");
			}
			boolean consentNow = Boolean.TRUE.equals(r.transcriptConsent());
			if (!consentNow && e.getTranscriptConsentAt() == null) {
				throw ApiException.badRequest("Record that the patient agreed to the meeting being transcribed, or turn off AI notes.");
			}
			if (consentNow && e.getTranscriptConsentAt() == null) {
				e.setTranscriptConsentAt(Instant.now());
				e.setTranscriptConsentBy(p.userId());
				audit.record(p.organizationId(), p.userId(), p.userId(), TRANSCRIPT_CONSENT,
						"Patient agreed to the meeting being transcribed for AI notes");
			}
		}
		if (e.getRecurrence() != null) {
			throw ApiException.badRequest("AI notes can't be set on a repeating meeting. Turn them on for one meeting at a time.");
		}
		e.setAiNotesWanted(true);
	}

	/* ── Reading notes ──────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public AiNotesView view(UserPrincipal p, UUID eventId) {
		CalEvent e = readable(p, eventId);
		CalMeetingNote n = notes.findByEventId(e.getId()).orElse(null);
		return toView(e, n);
	}

	/** Organizer's own meeting copy, or (for approved notes) a practice attendee or someone who can see the project. */
	private CalEvent readable(UserPrincipal p, UUID eventId) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalEvent e = events.findById(eventId).filter(x -> p.organizationId().equals(x.getOrganizationId()))
				.orElseThrow(() -> ApiException.notFound("Meeting not found."));
		if (isOrganizer(p, e)) {
			return e;
		}
		CalMeetingNote n = notes.findByEventId(eventId).orElse(null);
		if (n == null || !CalMeetingNote.APPROVED.equals(n.getStatus())) {
			throw ApiException.notFound("Meeting not found.");
		}
		if (e.hasCrmLink() && !links.canSee(p, e)) {
			throw ApiException.notFound("Meeting not found.");
		}
		Set<String> mine = teamMeetings.myEmails(p);
		boolean attendee = attendees.findByEventIdOrderByOrganizerDescDisplayNameAsc(e.getId()).stream()
				.anyMatch(a -> a.getEmail() != null && mine.contains(a.getEmail().toLowerCase(Locale.ROOT)));
		boolean projectMember = e.getProjectId() != null && RoleGuard.has(p, PmSupport.USE)
				&& projects.findByIdAndOrganizationId(e.getProjectId(), p.organizationId())
						.map(pr -> pmAccess.role(p, pr) != null).orElse(false);
		if (!attendee && !projectMember) {
			throw ApiException.notFound("Meeting not found.");
		}
		return e;
	}

	/** The organizer's own copy: made in Utessa by this person, in their own calendar. */
	private boolean isOrganizer(UserPrincipal p, CalEvent e) {
		return p.userId().equals(e.getCreatedByUserId()) && connections.findById(e.getConnectionId())
				.map(c -> c.getUserId().equals(p.userId())).orElse(false);
	}

	private CalEvent organizerOnly(UserPrincipal p, UUID eventId) {
		RoleGuard.requireOrgAccess(p, GoogleCalendarService.PERM);
		CalEvent e = events.findById(eventId).filter(x -> p.organizationId().equals(x.getOrganizationId()))
				.orElseThrow(() -> ApiException.notFound("Meeting not found."));
		if (!isOrganizer(p, e)) {
			throw ApiException.forbidden("Only the person who set up the meeting can review its AI notes.");
		}
		if (e.hasCrmLink() && !links.canSee(p, e)) {
			throw ApiException.forbidden("This meeting is linked to a record you can't open.");
		}
		return e;
	}

	/* ── Getting the transcript and making the draft ─────────────────── */

	/** "Check now" from the meeting: looks for the transcript at once. */
	public AiNotesView checkNow(UserPrincipal p, UUID eventId) {
		CalEvent e = organizerOnly(p, eventId);
		if (!e.isAiNotesWanted()) {
			throw ApiException.badRequest("AI notes were not turned on for this meeting.");
		}
		if (e.getEndsAt().isAfter(Instant.now())) {
			throw ApiException.badRequest("AI notes are made after the meeting ends.");
		}
		CalMeetingNote n = notes.findByEventId(eventId).orElse(null);
		if (n != null && (CalMeetingNote.APPROVED.equals(n.getStatus()) || CalMeetingNote.DRAFT.equals(n.getStatus()))) {
			throw ApiException.conflict("The notes are already made.");
		}
		process(eventId, true);
		return tx.execute(s -> view(p, eventId));
	}

	/** Meetings whose transcript should be looked for now (the job calls {@link #process} for each). */
	@Transactional(readOnly = true)
	public List<UUID> due() {
		Instant now = Instant.now();
		return events.findAiNotesDue(now.minus(FIRST_CHECK_AFTER), now.minus(GIVE_UP_AFTER).minus(Duration.ofHours(1)), now);
	}

	/**
	 * One look for a meeting's transcript. {@code manual} = the organizer pressed "Check now" (a failed or given-up
	 * attempt is tried again).
	 */
	public void process(UUID eventId, boolean manual) {
		CalEvent e = events.findById(eventId).orElse(null);
		if (e == null || !e.isAiNotesWanted() || e.getMeetUrl() == null) {
			return;
		}
		CalMeetingNote existing = notes.findByEventId(eventId).orElse(null);
		if (existing != null && !CalMeetingNote.WAITING.equals(existing.getStatus())
				&& !(manual && (CalMeetingNote.FAILED.equals(existing.getStatus()) || CalMeetingNote.NO_TRANSCRIPT.equals(existing.getStatus())))) {
			return;
		}
		String blocked = gate(e);
		if (blocked != null) {
			save(e, CalMeetingNote.FAILED, blocked, null);
			return;
		}
		Matcher m = MEET_CODE.matcher(e.getMeetUrl());
		if (!m.find()) {
			save(e, CalMeetingNote.FAILED, "This meeting has no Google Meet link to read a transcript from.", null);
			return;
		}
		String code = m.group(1);
		Instant now = Instant.now();
		try {
			JsonNode record = findRecord(e, code);
			if (record == null) {
				waitOrGiveUp(e, now, "No one joined the Google Meet call, so there is no transcript.");
				return;
			}
			if (!record.hasNonNull("endTime")) {
				save(e, CalMeetingNote.WAITING, null, record.path("name").asText(null));
				return;
			}
			Instant callEnded = Instant.parse(record.path("endTime").asText());
			String recordName = record.path("name").asText();
			JsonNode transcript = pickTranscript(e.getConnectionId(), recordName);
			if (transcript == null) {
				if (Duration.between(callEnded, now).compareTo(NO_TRANSCRIPT_AFTER) > 0) {
					save(e, CalMeetingNote.NO_TRANSCRIPT, "Transcription was not turned on in Google Meet for this call, so there is nothing to make notes from.", recordName);
				} else {
					save(e, CalMeetingNote.WAITING, null, recordName);
				}
				return;
			}
			String state = transcript.path("state").asText("");
			if (!"FILE_GENERATED".equals(state) && !"ENDED".equals(state)) {
				save(e, CalMeetingNote.WAITING, null, recordName);
				return;
			}
			String text = readTranscript(e.getConnectionId(), recordName, transcript.path("name").asText());
			audit.record(e.getOrganizationId(), null, e.getCreatedByUserId(), TRANSCRIPT_READ,
					"Read the Google Meet transcript of a meeting (" + text.length() + " characters) for AI notes");
			if (text.isBlank()) {
				save(e, CalMeetingNote.NO_TRANSCRIPT, "The transcript was empty.", recordName);
				return;
			}
			LocalDate day = e.getStartsAt().atZone(GoogleSyncService.zoneOf(e.getTimeZone())).toLocalDate();
			MeetingSummarizer.Result result = summarizer.summarize(e.getPrivateTitle() != null ? e.getPrivateTitle() : e.getTitle(), day, text);
			saveDraft(e, recordName, transcript.path("name").asText(null), text, result);
			audit.record(e.getOrganizationId(), null, e.getCreatedByUserId(), AI_NOTES_MADE,
					"AI notes drafted (" + result.decisions().size() + " decisions, " + result.actionItems().size()
							+ " action items) with " + result.model() + "; waiting for review");
		} catch (GoogleApiException ex) {
			if (ex.status() == 403 || ex.status() == 401) {
				save(e, CalMeetingNote.FAILED, "Google did not allow Utessa to read this transcript (" + ex.getMessage()
						+ "). Check that you allowed transcript access on My profile and that your Workspace edition has Meet transcripts.", null);
			} else {
				retryLater(e, "Google could not be reached: " + ex.getMessage());
			}
		} catch (ApiException ex) {
			// No usable token (reconnect needed).
			save(e, CalMeetingNote.FAILED, ex.getMessage(), null);
		} catch (MeetingSummarizer.SummaryException ex) {
			save(e, CalMeetingNote.FAILED, ex.getMessage(), null);
		} catch (RuntimeException ex) {
			log.warn("AI meeting notes failed for event {}: {}", eventId, ex.getMessage());
			retryLater(e, "Something went wrong reading the transcript. Utessa will try again.");
		}
	}

	/** Why this meeting can't get AI notes right now (rules may have changed since it was booked), or null. */
	private String gate(CalEvent e) {
		CalendarSettingsService.AiRules rules = settings.aiRules(e.getOrganizationId());
		if (!rules.active()) {
			return "AI meeting notes are turned off for your practice (or a BAA confirmation was removed).";
		}
		CalConnection c = connections.findById(e.getConnectionId()).orElse(null);
		if (c == null || !c.isConnected()) {
			return "Your Google account needs to be connected again.";
		}
		if (c.getHostedDomain() == null) {
			return "AI notes need a Google Workspace account.";
		}
		if (c.getScopes() == null || !c.getScopes().contains(GoogleClient.SCOPE_MEET_READ)) {
			return "Allow Utessa to read your Meet transcripts on My profile, then choose Check now.";
		}
		if (e.hasCrmLink() && (!rules.patientMeetings() || e.getTranscriptConsentAt() == null)) {
			return "Patient meetings need the practice setting and the patient's consent to transcription.";
		}
		return null;
	}

	/** The call (conference record) of this meeting: the one that ran closest to the booked time. */
	private JsonNode findRecord(CalEvent e, String code) {
		String filter = "space.meeting_code=\"" + code + "\"";
		JsonNode page = tokens.meetGet(e.getConnectionId(), "/conferenceRecords?filter=" + GoogleClient.enc(filter));
		JsonNode best = null;
		long bestGap = Long.MAX_VALUE;
		Instant windowStart = e.getStartsAt().minus(Duration.ofHours(2));
		Instant windowEnd = e.getEndsAt().plus(Duration.ofHours(3));
		for (JsonNode r : page.path("conferenceRecords")) {
			Instant start;
			try {
				start = Instant.parse(r.path("startTime").asText());
			} catch (Exception ex) {
				continue;
			}
			if (start.isBefore(windowStart) || start.isAfter(windowEnd)) {
				continue;
			}
			long gap = Math.abs(Duration.between(e.getStartsAt(), start).toSeconds());
			if (gap < bestGap) {
				best = r;
				bestGap = gap;
			}
		}
		return best;
	}

	private JsonNode pickTranscript(UUID connectionId, String recordName) {
		JsonNode page = tokens.meetGet(connectionId, "/" + recordName + "/transcripts");
		JsonNode best = null;
		for (JsonNode t : page.path("transcripts")) {
			String state = t.path("state").asText("");
			if ("FILE_GENERATED".equals(state)) {
				return t;
			}
			if (best == null || "ENDED".equals(state)) {
				best = t;
			}
		}
		return best;
	}

	/** "Name: words" lines, in order. Speaker names come from the call's participants. */
	private String readTranscript(UUID connectionId, String recordName, String transcriptName) {
		Map<String, String> names = new HashMap<>();
		String pageToken = null;
		int pages = 0;
		do {
			JsonNode page = tokens.meetGet(connectionId, "/" + recordName + "/participants?pageSize=100"
					+ (pageToken == null ? "" : "&pageToken=" + GoogleClient.enc(pageToken)));
			for (JsonNode pt : page.path("participants")) {
				String name = pt.path("signedinUser").path("displayName").asText(
						pt.path("anonymousUser").path("displayName").asText(pt.path("phoneUser").path("displayName").asText("")));
				names.put(pt.path("name").asText(), name.isBlank() ? "Someone" : name);
			}
			pageToken = blankToNull(page.path("nextPageToken").asText(null));
			pages++;
		} while (pageToken != null && pages < 10);

		StringBuilder out = new StringBuilder();
		pageToken = null;
		pages = 0;
		do {
			JsonNode page = tokens.meetGet(connectionId, "/" + transcriptName + "/entries?pageSize=100"
					+ (pageToken == null ? "" : "&pageToken=" + GoogleClient.enc(pageToken)));
			for (JsonNode en : page.path("transcriptEntries")) {
				String text = en.path("text").asText("").strip();
				if (text.isEmpty()) {
					continue;
				}
				out.append(names.getOrDefault(en.path("participant").asText(), "Someone")).append(": ").append(text).append('\n');
			}
			pageToken = blankToNull(page.path("nextPageToken").asText(null));
			pages++;
		} while (pageToken != null && pages < MAX_ENTRY_PAGES && out.length() < MeetingSummarizer.MAX_TRANSCRIPT);
		return out.toString();
	}

	private void waitOrGiveUp(CalEvent e, Instant now, String giveUpMessage) {
		if (Duration.between(e.getEndsAt(), now).compareTo(GIVE_UP_AFTER) > 0) {
			save(e, CalMeetingNote.NO_TRANSCRIPT, giveUpMessage, null);
		} else {
			save(e, CalMeetingNote.WAITING, null, null);
		}
	}

	private void retryLater(CalEvent e, String error) {
		tx.executeWithoutResult(s -> {
			CalMeetingNote n = rowFor(e);
			n.setStatus(CalMeetingNote.WAITING);
			n.setLastError(cut(error, 500));
			n.setChecks(n.getChecks() + 1);
			n.setNextCheckAt(nextCheck(n.getChecks()));
			notes.save(n);
		});
	}

	private void save(CalEvent e, String status, String error, String recordName) {
		tx.executeWithoutResult(s -> {
			CalMeetingNote n = rowFor(e);
			n.setStatus(status);
			n.setLastError(cut(error, 500));
			if (recordName != null) {
				n.setConferenceRecord(cut(recordName, 255));
			}
			n.setChecks(n.getChecks() + 1);
			n.setNextCheckAt(CalMeetingNote.WAITING.equals(status) ? nextCheck(n.getChecks()) : null);
			notes.save(n);
		});
	}

	private void saveDraft(CalEvent e, String recordName, String transcriptName, String text, MeetingSummarizer.Result r) {
		int keepDays = settings.aiRules(e.getOrganizationId()).keepDays();
		tx.executeWithoutResult(s -> {
			CalMeetingNote n = rowFor(e);
			n.setStatus(CalMeetingNote.DRAFT);
			n.setConferenceRecord(cut(recordName, 255));
			n.setTranscriptName(cut(transcriptName, 255));
			n.setTranscriptText(keepDays > 0 ? text : null);
			n.setTranscriptExpiresAt(keepDays > 0 ? Instant.now().plus(Duration.ofDays(keepDays)) : null);
			n.setSummary(r.summary());
			n.setDecisions(json(r.decisions()));
			n.setActionItems(json(r.actionItems().stream()
					.map(i -> new ActionItem(i.title(), i.owner(), i.dueDate(), null, Boolean.TRUE)).toList()));
			n.setModel(cut(r.model(), 80));
			n.setLastError(null);
			n.setChecks(n.getChecks() + 1);
			n.setNextCheckAt(null);
			notes.save(n);
		});
	}

	private CalMeetingNote rowFor(CalEvent e) {
		return notes.findByEventId(e.getId()).orElseGet(() -> {
			CalMeetingNote n = new CalMeetingNote();
			n.setOrganizationId(e.getOrganizationId());
			n.setEventId(e.getId());
			return n;
		});
	}

	/** Every 10 minutes for the first hour, then every 30 minutes. */
	private static Instant nextCheck(int checks) {
		return Instant.now().plus(checks < 6 ? Duration.ofMinutes(10) : Duration.ofMinutes(30));
	}

	/* ── Review: edit, approve, discard ─────────────────────────────── */

	@Transactional
	public AiNotesView edit(UserPrincipal p, UUID eventId, AiNotesRequest r) {
		CalEvent e = organizerOnly(p, eventId);
		CalMeetingNote n = draft(eventId);
		applyEdits(n, r);
		notes.save(n);
		return toView(e, n);
	}

	/**
	 * Approves the notes: they are saved where the meeting belongs (CRM records' timeline; project and team meetings
	 * keep them on the meeting) and each ticked action item becomes a task: a CRM task for patient meetings, a project
	 * task for project meetings, otherwise a My work task. All or nothing.
	 */
	@Transactional
	public AiNotesApproved approve(UserPrincipal p, UUID eventId, AiNotesRequest r) {
		CalEvent e = organizerOnly(p, eventId);
		CalMeetingNote n = draft(eventId);
		applyEdits(n, r);
		if (n.getSummary() == null || n.getSummary().isBlank()) {
			throw ApiException.badRequest("Write a summary before approving.");
		}
		List<ActionItem> items = read(n.getActionItems(), new TypeReference<List<ActionItem>>() { });
		List<String> decisions = read(n.getDecisions(), new TypeReference<List<String>>() { });
		String title = links.titleFor(p, e);
		String when = MeetingTimeline.when(e);
		String destination = destination(e);
		boolean notesSaved = false;
		if (DEST_CRM.equals(destination)) {
			crm.log(p, ActivityType.MEETING, e.getPatientId(), e.getOpportunityId(), e.getReferralId(),
					"AI meeting notes: " + title, when + "\n\n" + noteText(n.getSummary(), decisions, items));
			notesSaved = true;
		}
		int made = 0;
		ZoneId zone = GoogleSyncService.zoneOf(e.getTimeZone());
		for (ActionItem item : items) {
			if (!Boolean.TRUE.equals(item.create())) {
				continue;
			}
			UUID assignee = item.assigneeUserId() == null ? p.userId() : item.assigneeUserId();
			if (memberships.findByUserIdAndOrganizationId(assignee, p.organizationId()).isEmpty()) {
				throw ApiException.badRequest("“" + item.title() + "” is given to someone who is not in your practice.");
			}
			String taskTitle = cut(item.title().strip(), 255);
			String notesText = "From the meeting “" + title + "” on " + when + ".";
			switch (destination) {
				case DEST_CRM -> {
					RoleGuard.requireOrgAccess(p, "crmtasks");
					crmTasks.createSystemTask(p, e.getPatientId(), e.getOpportunityId(), e.getReferralId(), taskTitle,
							"FOLLOW_UP", Priority.MEDIUM, item.dueDate() == null ? null : item.dueDate().atTime(17, 0).atZone(zone).toInstant(),
							assignee);
				}
				case DEST_PROJECT -> pmTasks.create(p, e.getProjectId(), new PmDtos.TaskRequest(taskTitle, notesText, null,
						List.of(assignee), null, null, null, item.dueDate(), null, null, null, null, null, null, null, null, null,
						null, null));
				default -> workspace.createTask(p, new WorkspaceDtos.TaskRequest(taskTitle, notesText, null, null,
						item.dueDate(), assignee));
			}
			made++;
		}
		n.setStatus(CalMeetingNote.APPROVED);
		n.setApprovedBy(p.userId());
		n.setApprovedAt(Instant.now());
		n.setLastError(null);
		if (settings.aiRules(p.organizationId()).keepDays() == 0) {
			n.setTranscriptText(null);
			n.setTranscriptExpiresAt(null);
		}
		notes.save(n);
		audit.record(p.organizationId(), p.userId(), p.userId(), AI_NOTES_APPROVED,
				"Approved AI meeting notes" + (notesSaved ? " (saved to the linked records)" : "") + "; " + made
						+ (made == 1 ? " task" : " tasks") + " made");
		return new AiNotesApproved(toView(e, n), made, notesSaved);
	}

	@Transactional
	public AiNotesView discard(UserPrincipal p, UUID eventId) {
		CalEvent e = organizerOnly(p, eventId);
		CalMeetingNote n = notes.findByEventId(eventId).orElseThrow(() -> ApiException.notFound("There are no AI notes for this meeting."));
		if (CalMeetingNote.APPROVED.equals(n.getStatus())) {
			throw ApiException.conflict("These notes were already approved.");
		}
		n.setStatus(CalMeetingNote.DISCARDED);
		n.setTranscriptText(null);
		n.setTranscriptExpiresAt(null);
		n.setSummary(null);
		n.setDecisions(null);
		n.setActionItems(null);
		n.setNextCheckAt(null);
		notes.save(n);
		audit.record(p.organizationId(), p.userId(), p.userId(), AI_NOTES_DISCARDED, "Discarded AI meeting notes");
		return toView(e, n);
	}

	private CalMeetingNote draft(UUID eventId) {
		CalMeetingNote n = notes.findByEventId(eventId).orElseThrow(() -> ApiException.notFound("There are no AI notes for this meeting yet."));
		if (!CalMeetingNote.DRAFT.equals(n.getStatus())) {
			throw ApiException.conflict(CalMeetingNote.APPROVED.equals(n.getStatus()) ? "These notes were already approved." : "There is no draft to review.");
		}
		return n;
	}

	private static void applyEdits(CalMeetingNote n, AiNotesRequest r) {
		if (r == null) {
			return;
		}
		if (r.summary() != null) {
			String s = r.summary().strip();
			if (s.length() > 8000) {
				throw ApiException.badRequest("Keep the summary under 8,000 characters.");
			}
			n.setSummary(s);
		}
		if (r.decisions() != null) {
			List<String> clean = r.decisions().stream().filter(d -> d != null && !d.isBlank()).map(d -> cut(d.strip(), 1000)).toList();
			if (clean.size() > 50) {
				throw ApiException.badRequest("Keep it to 50 decisions.");
			}
			n.setDecisions(json(clean));
		}
		if (r.actionItems() != null) {
			List<ActionItem> clean = new ArrayList<>();
			for (ActionItem a : r.actionItems()) {
				if (a == null || a.title() == null || a.title().isBlank()) {
					continue;
				}
				clean.add(new ActionItem(cut(a.title().strip(), 255), a.owner() == null ? null : cut(a.owner().strip(), 150),
						a.dueDate(), a.assigneeUserId(), a.create() == null ? Boolean.TRUE : a.create()));
			}
			if (clean.size() > 50) {
				throw ApiException.badRequest("Keep it to 50 action items.");
			}
			n.setActionItems(json(clean));
		}
	}

	/** Removes transcript text past the practice's keep date (the job calls this). */
	@Transactional
	public int clearExpiredTranscripts() {
		return notes.clearExpiredTranscripts(Instant.now());
	}

	/* ── Views ─────────────────────────────────────────────────────── */

	public static String destination(CalEvent e) {
		if (e.hasCrmLink()) {
			return DEST_CRM;
		}
		return e.getProjectId() != null ? DEST_PROJECT : DEST_WORKSPACE;
	}

	private AiNotesView toView(CalEvent e, CalMeetingNote n) {
		if (n == null) {
			return new AiNotesView(e.getId(), e.isAiNotesWanted() ? CalMeetingNote.WAITING : null, null, List.of(), List.of(),
					null, null, null, null, destination(e), false, null);
		}
		String approver = n.getApprovedBy() == null ? null : users.findById(n.getApprovedBy()).map(User::getFullName).orElse(null);
		return new AiNotesView(e.getId(), n.getStatus(), n.getSummary(),
				read(n.getDecisions(), new TypeReference<List<String>>() { }),
				read(n.getActionItems(), new TypeReference<List<ActionItem>>() { }),
				n.getLastError(), n.getUpdatedAt(), approver, n.getApprovedAt(), destination(e), n.getTranscriptText() != null,
				n.getModel());
	}

	static String noteText(String summary, List<String> decisions, List<ActionItem> items) {
		StringBuilder b = new StringBuilder(summary == null ? "" : summary.strip());
		if (!decisions.isEmpty()) {
			b.append("\n\nDecisions:");
			decisions.forEach(d -> b.append("\n- ").append(d));
		}
		if (!items.isEmpty()) {
			b.append("\n\nAction items:");
			items.forEach(i -> b.append("\n- ").append(i.title())
					.append(i.owner() == null ? "" : " (" + i.owner() + ")")
					.append(i.dueDate() == null ? "" : " by " + i.dueDate()));
		}
		return b.toString();
	}

	private static String json(Object value) {
		try {
			return JSON.writeValueAsString(value);
		} catch (Exception ex) {
			return "[]";
		}
	}

	private static <T> List<T> read(String text, TypeReference<List<T>> type) {
		if (text == null || text.isBlank()) {
			return List.of();
		}
		try {
			List<T> out = JSON.readValue(text, type);
			return out == null ? List.of() : out;
		} catch (Exception ex) {
			return List.of();
		}
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v;
	}

	private static String cut(String v, int max) {
		return v == null ? null : v.length() > max ? v.substring(0, max) : v;
	}
}
