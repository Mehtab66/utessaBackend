package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;

import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.application.MeetingNotesJob;
import com.crm.crm_backend.calendar.application.MeetingSummarizer;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.domain.CalMeetingNote;
import com.crm.crm_backend.calendar.infrastructure.CalMeetingNoteRepository;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.infrastructure.PmTaskRepository;
import com.crm.crm_backend.workspace.infrastructure.WorkspaceTaskRepository;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Phase 7: AI meeting notes. Blocked until the practice turns them on with both BAAs; each person allows transcript
 * access; Utessa reads Google's transcript after the meeting (no bot), Claude drafts notes, and nothing is saved or
 * turned into tasks until the organizer approves. Patient meetings need the setting and the patient's consent.
 */
class GoogleCalendarAiNotesIntegrationTest extends GoogleMeetingFakeTestBase {

	@MockitoBean
	MeetingSummarizer summarizer;
	@Autowired
	MeetingNotesJob notesJob;
	@Autowired
	CalMeetingNoteRepository notes;
	@Autowired
	WorkspaceTaskRepository workspaceTasks;
	@Autowired
	PmTaskRepository pmTasks;

	@BeforeEach
	void ai() {
		when(summarizer.configured()).thenReturn(true);
		when(summarizer.summarize(anyString(), any(), anyString())).thenReturn(new MeetingSummarizer.Result(
				"The team agreed to move intake to the new form.",
				List.of("Use the new intake form from Monday"),
				List.of(new MeetingSummarizer.Item("Call the lab about results", "Sam", LocalDate.now().plusDays(3)),
						new MeetingSummarizer.Item("Order new clipboards", null, null)),
				"claude-test"));
	}

	// ── helpers ──────────────────────────────────────────────────────────

	void turnOnAi() throws Exception {
		call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "baaConfirmed", true,
				"aiBaaConfirmed", true, "aiNotesEnabled", true), 200);
	}

	/** The popup flow again, this time also allowing Meet transcripts (incremental consent). */
	void allowTranscripts(Person who, String sub) throws Exception {
		when(google.exchangeCode("code-" + sub)).thenReturn(tokenResponse(ALL_SCOPES + " " + GoogleClient.SCOPE_MEET_READ,
				"dana@practice.example", "practice.example", sub));
		when(google.authorizeUrl(anyString(), anyString(), eq(true))).thenReturn("https://accounts.google.com/o/oauth2/v2/auth?meet");
		mvc.perform(get("/api/v1/calendar/google/oauth/url?meet=true").cookie(who.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(google, atLeastOnce()).authorizeUrl(state.capture(), eq(who.email()), eq(true));
		mvc.perform(get("/api/v1/calendar/google/oauth/callback").param("code", "code-" + sub).param("state", state.getValue()))
				.andExpect(status().isOk());
	}

	/** A meeting with AI notes that ended 90 minutes ago, and Google's finished transcript for it. */
	UUID endedMeetingWithTranscript(Map<String, Object> extra, Object... more) throws Exception {
		Map<String, Object> m = meeting(null, List.of(colleague.email()), "aiNotes", true);
		m.putAll(extra);
		for (int i = 0; i + 1 < more.length; i += 2) {
			m.put((String) more[i], more[i + 1]);
		}
		UUID id = UUID.fromString(created(m).at("/event/id").asText());
		Instant began = Instant.now().minus(Duration.ofHours(2));
		CalEvent e = events.findById(id).orElseThrow();
		e.setStartsAt(began);
		e.setEndsAt(began.plus(Duration.ofMinutes(30)));
		events.save(e);
		transcript(began, true);
		return id;
	}

	void transcript(Instant began, boolean hasTranscript) throws Exception {
		doAnswer(inv -> {
			String path = inv.getArgument(1);
			if (path.startsWith("/conferenceRecords?filter=")) {
				assertThat(path).contains("abc-defg-hij");
				return json.readTree("{\"conferenceRecords\":[{\"name\":\"conferenceRecords/rec1\",\"startTime\":\"" + began.plusSeconds(60)
						+ "\",\"endTime\":\"" + began.plus(Duration.ofMinutes(31)) + "\"}]}");
			}
			if (path.equals("/conferenceRecords/rec1/transcripts")) {
				return json.readTree(hasTranscript
						? "{\"transcripts\":[{\"name\":\"conferenceRecords/rec1/transcripts/t1\",\"state\":\"FILE_GENERATED\"}]}"
						: "{}");
			}
			if (path.startsWith("/conferenceRecords/rec1/participants")) {
				return json.readTree("{\"participants\":[{\"name\":\"conferenceRecords/rec1/participants/p1\",\"signedinUser\":{\"displayName\":\"Dana\"}},"
						+ "{\"name\":\"conferenceRecords/rec1/participants/p2\",\"anonymousUser\":{\"displayName\":\"Sam\"}}]}");
			}
			if (path.startsWith("/conferenceRecords/rec1/transcripts/t1/entries")) {
				return json.readTree("{\"transcriptEntries\":["
						+ "{\"participant\":\"conferenceRecords/rec1/participants/p1\",\"text\":\"Let's switch intake to the new form on Monday.\"},"
						+ "{\"participant\":\"conferenceRecords/rec1/participants/p2\",\"text\":\"I will call the lab about the results.\"}]}");
			}
			throw new IllegalStateException("unexpected Meet call " + path);
		}).when(google).meetGet(anyString(), anyString());
	}

	ResultActions approve(Person who, UUID id, Object body) throws Exception {
		return mvc.perform(post("/api/v1/calendar/meetings/" + id + "/ai-notes/approve").cookie(who.cookie())
				.contentType("application/json").content(json.writeValueAsString(body)));
	}

	// ── tests ────────────────────────────────────────────────────────────

	@Test
	void aiNotesNeedBothBaasAndRemovingOneTurnsThemOff() throws Exception {
		ResultActions early = mvc.perform(put("/api/v1/calendar/settings").cookie(owner.cookie()).contentType("application/json")
				.content(json.writeValueAsString(Map.of("googleEnabled", true, "aiNotesEnabled", true))));
		early.andExpect(status().isBadRequest());
		assertThat(message(early)).contains("both BAAs");

		turnOnAi();
		JsonNode s = call(owner, get("/api/v1/calendar/settings"), null, 200);
		assertThat(s.path("aiNotesEnabled").asBoolean()).isTrue();
		assertThat(s.path("aiBaaConfirmedByName").asText()).isEqualTo("OWNER Tester");
		assertThat(call(owner, get("/api/v1/calendar/google/status"), null, 200).path("aiNotesEnabled").asBoolean()).isTrue();

		JsonNode off = call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "aiBaaConfirmed", false), 200);
		assertThat(off.path("aiNotesEnabled").asBoolean()).isFalse();
		assertThat(audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org))
				.anyMatch(a -> a.getDetail() != null && a.getDetail().contains("a BAA confirmation was removed"));

		// Only owners/admins change these settings.
		call(colleague, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "aiNotesEnabled", false), 403);
	}

	@Test
	void askingForAiNotesNeedsThePracticeSwitchAndTranscriptAccess() throws Exception {
		ResultActions off = create(owner, meeting(null, List.of(), "aiNotes", true));
		off.andExpect(status().isBadRequest());
		assertThat(message(off)).contains("not turned on");

		turnOnAi();
		ResultActions noScope = create(owner, meeting(null, List.of(), "aiNotes", true));
		noScope.andExpect(status().isBadRequest());
		assertThat(message(noScope)).contains("read your Meet transcripts");

		allowTranscripts(owner, "sub-meet");
		assertThat(call(owner, get("/api/v1/calendar/google/status"), null, 200).path("meetTranscripts").asBoolean()).isTrue();

		ResultActions noMeet = create(owner, meeting(null, List.of(), "aiNotes", true, "meet", false));
		noMeet.andExpect(status().isBadRequest());
		assertThat(message(noMeet)).contains("Google Meet");

		JsonNode ok = created(meeting(null, List.of(), "aiNotes", true));
		assertThat(ok.at("/event/aiNotes").asBoolean()).isTrue();
	}

	@Test
	void afterTheMeetingADraftIsMadeAndNothingIsSavedUntilApproved() throws Exception {
		turnOnAi();
		allowTranscripts(owner, "sub-meet");
		UUID id = endedMeetingWithTranscript(Map.of());

		long tasksBefore = workspaceTasks.count();
		notesJob.runOnce();

		ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
		verify(summarizer).summarize(eq("Weekly huddle"), any(), sent.capture());
		assertThat(sent.getValue()).contains("Dana: Let's switch intake").contains("Sam: I will call the lab");

		JsonNode draft = call(owner, get("/api/v1/calendar/meetings/" + id + "/ai-notes"), null, 200);
		assertThat(draft.path("status").asText()).isEqualTo("DRAFT");
		assertThat(draft.path("summary").asText()).contains("new form");
		assertThat(draft.path("actionItems")).hasSize(2);
		assertThat(draft.path("destination").asText()).isEqualTo("WORKSPACE");
		assertThat(draft.path("transcriptKept").asBoolean()).isFalse();
		CalMeetingNote row = notes.findByEventId(id).orElseThrow();
		assertThat(row.getTranscriptText()).isNull();
		assertThat(workspaceTasks.count()).isEqualTo(tasksBefore);
		assertThat(audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org)).extracting(a -> a.getAction())
				.contains("TRANSCRIPT_READ", "AI_NOTES_MADE");

		// The organizer's bell says the notes are ready.
		JsonNode bell = call(owner, get("/api/v1/calendar/google/alerts"), null, 200);
		assertThat(bell).anyMatch(a -> a.path("kind").asText().equals("AI_NOTES") && a.path("link").asText().contains("notes=1"));

		// Drafts are the organizer's only.
		call(colleague, get("/api/v1/calendar/meetings/" + id + "/ai-notes"), null, 404);
		approve(colleague, id, Map.of()).andExpect(status().isForbidden());

		// Edit, then approve one of the two action items for the colleague.
		call(owner, put("/api/v1/calendar/meetings/" + id + "/ai-notes"), Map.of("summary", "Intake moves to the new form."), 200);
		Map<String, Object> first = new HashMap<>(Map.of("title", "Call the lab about results", "assigneeUserId", colleague.userId().toString(),
				"dueDate", LocalDate.now().plusDays(3).toString(), "create", true));
		Map<String, Object> second = Map.of("title", "Order new clipboards", "create", false);
		JsonNode done = json.readTree(approve(owner, id, Map.of("actionItems", List.of(first, second)))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(done.path("tasksCreated").asInt()).isEqualTo(1);
		assertThat(done.at("/notes/status").asText()).isEqualTo("APPROVED");
		assertThat(done.at("/notes/summary").asText()).isEqualTo("Intake moves to the new form.");
		assertThat(workspaceTasks.findAll()).anyMatch(t -> "Call the lab about results".equals(t.getTitle())
				&& colleague.userId().equals(t.getAssigneeUserId()));
		assertThat(workspaceTasks.findAll()).noneMatch(t -> "Order new clipboards".equals(t.getTitle()));

		// Approved notes can be read by the invited colleague, and can't be approved twice.
		assertThat(call(colleague, get("/api/v1/calendar/meetings/" + id + "/ai-notes"), null, 200).path("status").asText()).isEqualTo("APPROVED");
		approve(owner, id, Map.of()).andExpect(status().isConflict());
		call(outsiderMember, get("/api/v1/calendar/meetings/" + id + "/ai-notes"), null, 404);
	}

	@Test
	void projectMeetingTasksGoToTheProject() throws Exception {
		turnOnAi();
		allowTranscripts(owner, "sub-meet");
		PmProject pr = project(false);
		UUID id = endedMeetingWithTranscript(Map.of("kind", "PROJECT", "projectId", pr.getId().toString()));
		notesJob.runOnce();
		assertThat(call(owner, get("/api/v1/calendar/meetings/" + id + "/ai-notes"), null, 200).path("destination").asText()).isEqualTo("PROJECT");
		approve(owner, id, Map.of("actionItems", List.of(Map.of("title", "Update the intake checklist", "create", true))))
				.andExpect(status().isOk());
		assertThat(pmTasks.findAll()).anyMatch(t -> pr.getId().equals(t.getProjectId()) && "Update the intake checklist".equals(t.getTitle()));
	}

	@Test
	void withoutATranscriptTheMeetingIsMarkedAndTheAiIsNeverCalled() throws Exception {
		turnOnAi();
		allowTranscripts(owner, "sub-meet");
		UUID id = endedMeetingWithTranscript(Map.of());
		transcript(events.findById(id).orElseThrow().getStartsAt(), false);
		notesJob.runOnce();
		JsonNode v = call(owner, get("/api/v1/calendar/meetings/" + id + "/ai-notes"), null, 200);
		assertThat(v.path("status").asText()).isEqualTo("NO_TRANSCRIPT");
		assertThat(v.path("error").asText()).contains("Transcription was not turned on");
		verify(summarizer, never()).summarize(anyString(), any(), anyString());
	}

	@Test
	void turningAiOffStopsMeetingsAlreadyBooked() throws Exception {
		turnOnAi();
		allowTranscripts(owner, "sub-meet");
		UUID id = endedMeetingWithTranscript(Map.of());
		call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "aiNotesEnabled", false), 200);
		notesJob.runOnce();
		JsonNode v = call(owner, get("/api/v1/calendar/meetings/" + id + "/ai-notes"), null, 200);
		assertThat(v.path("status").asText()).isEqualTo("FAILED");
		verify(summarizer, never()).summarize(anyString(), any(), anyString());
	}

	@Test
	void patientMeetingsAreLeftOutUnlessAllowedAndTheyAgreed() throws Exception {
		turnOnAi();
		allowTranscripts(owner, "sub-meet");
		UUID patient = UUID.fromString(call(owner, post("/api/v1/crm/patients"),
				Map.of("firstName", "Jane", "lastName", "Doe"), 201).get("id").asText());
		Map<String, Object> links = Map.of("patientId", patient.toString());

		ResultActions notAllowed = create(owner, meeting(null, List.of(), "aiNotes", true, "links", links));
		notAllowed.andExpect(status().isBadRequest());
		assertThat(message(notAllowed)).contains("does not allow AI notes for patient meetings");

		call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "aiPatientMeetings", true), 200);
		ResultActions noConsent = create(owner, meeting(null, List.of(), "aiNotes", true, "links", links));
		noConsent.andExpect(status().isBadRequest());
		assertThat(message(noConsent)).contains("agreed to the meeting being transcribed");

		JsonNode ok = created(meeting(null, List.of(), "aiNotes", true, "links", links, "transcriptConsent", true));
		UUID id = UUID.fromString(ok.at("/event/id").asText());
		assertThat(events.findById(id).orElseThrow().getTranscriptConsentAt()).isNotNull();
		assertThat(audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org)).anyMatch(a -> "TRANSCRIPT_CONSENT".equals(a.getAction()));

		// Team meetings can't carry patient links at all.
		ResultActions team = create(owner, meeting("TEAM", List.of(colleague.email()), "links", links));
		team.andExpect(status().isBadRequest());
	}
}
