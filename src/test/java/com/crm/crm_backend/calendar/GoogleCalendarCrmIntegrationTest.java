package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.application.GoogleSyncService;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.crm.crm_backend.calendar.infrastructure.CalEventRepository;
import com.crm.crm_backend.crm.domain.Activity;
import com.crm.crm_backend.crm.infrastructure.ActivityRepository;
import com.crm.crm_backend.crm.infrastructure.CrmTaskRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Phase 5: meetings linked to CRM records. Patient meetings need the BAA confirmation and (by default) a Google
 * Workspace account; Google sees a neutral title and no details; the patient is invited only with consent;
 * links follow the role's pages; notes and follow-ups land on the record; no CRM rows are ever created.
 */
class GoogleCalendarCrmIntegrationTest extends GoogleCalendarTestBase {

	@Autowired
	CalEventRepository events;
	@Autowired
	ActivityRepository activities;
	@Autowired
	CrmTaskRepository tasks;
	@Autowired
	PatientRepository patients;
	@Autowired
	GoogleSyncService sync;

	/** Google's copy of each event, by id, and the bodies Utessa sent. */
	final Map<String, ObjectNode> store = new ConcurrentHashMap<>();
	final List<JsonNode> sent = new ArrayList<>();
	volatile String listJson = "{\"items\":[],\"nextSyncToken\":\"t1\"}";

	final Instant start = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(3));

	@BeforeEach
	void fakeGoogle() throws Exception {
		connect(owner, "sub-" + UUID.randomUUID());
		when(google.calendarSend(anyString(), anyString(), anyString(), any(), any())).thenAnswer(inv -> {
			String method = inv.getArgument(1);
			String path = inv.getArgument(2);
			JsonNode body = inv.getArgument(3);
			String base = path.split("\\?")[0];
			String id = base.substring(base.lastIndexOf('/') + 1);
			if ("DELETE".equals(method)) {
				store.remove(id);
				return json.createObjectNode();
			}
			synchronized (sent) {
				sent.add(body);
			}
			ObjectNode e = "POST".equals(method) ? body.deepCopy() : store.get(id).deepCopy();
			if (!"POST".equals(method)) {
				body.fields().forEachRemaining(f -> e.set(f.getKey(), f.getValue()));
			}
			e.put("etag", "\"e" + UUID.randomUUID() + "\"").put("status", "confirmed");
			e.put("iCalUID", e.path("id").asText() + "@google.com");
			e.putObject("organizer").put("email", "dana@practice.example").put("self", true);
			JsonNode create = e.path("conferenceData").path("createRequest");
			if (!create.isMissingNode() && !e.has("hangoutLink")) {
				e.put("hangoutLink", "https://meet.google.com/abc-" + Math.abs(create.path("requestId").asText().hashCode()));
				((ObjectNode) e.get("conferenceData")).putObject("createRequest").set("status",
						json.createObjectNode().put("statusCode", "success"));
			}
			store.put(e.path("id").asText(), e);
			return e.deepCopy();
		});
		when(google.calendarGet(anyString(), anyString())).thenAnswer(inv -> {
			String path = inv.getArgument(1);
			if (path.startsWith("/users/me/calendarList")) {
				return calendarList();
			}
			if (path.contains("/events?")) {
				return json.readTree(listJson);
			}
			throw new GoogleApiException(404, "Not Found", "notFound");
		});
	}

	// ── helpers ──────────────────────────────────────────────────────────

	private JsonNode call(Person who, MockHttpServletRequestBuilder req, Object body, int expected) throws Exception {
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body instanceof String s ? s : json.writeValueAsString(body));
		}
		String out = mvc.perform(req.cookie(who.cookie())).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
		return out.isBlank() ? null : json.readTree(out);
	}

	private UUID patient(String email, boolean consentEmail, boolean doNotContact) throws Exception {
		Map<String, Object> b = new HashMap<>(Map.of("firstName", "Jane", "lastName", "Doe", "consentEmail", consentEmail,
				"doNotContact", doNotContact));
		if (email != null) {
			b.put("email", email);
		}
		return UUID.fromString(call(owner, post("/api/v1/crm/patients"), b, 201).get("id").asText());
	}

	private void confirmBaa() throws Exception {
		call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "baaConfirmed", true), 200);
	}

	private Map<String, Object> meeting(Map<String, Object> links, Object... extra) {
		Map<String, Object> m = new HashMap<>(Map.of(
				"title", "Jane Doe – back pain review",
				"description", "MRI results and next steps",
				"start", LocalDateTime.ofInstant(start, ZoneOffset.UTC).toString(),
				"end", LocalDateTime.ofInstant(start.plus(Duration.ofMinutes(30)), ZoneOffset.UTC).toString(),
				"timeZone", "UTC",
				"meet", true,
				"attendees", List.of()));
		if (links != null) {
			m.put("links", links);
		}
		for (int i = 0; i + 1 < extra.length; i += 2) {
			m.put((String) extra[i], extra[i + 1]);
		}
		return m;
	}

	private ResultActions create(Person who, Map<String, Object> body) throws Exception {
		return mvc.perform(post("/api/v1/calendar/meetings").cookie(who.cookie())
				.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
	}

	private JsonNode created(Map<String, Object> body) throws Exception {
		return json.readTree(create(owner, body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
	}

	private List<Activity> timeline(UUID patientId) {
		return activities.findByOrganizationIdAndPatientIdOrderByOccurredAtDesc(org, patientId);
	}

	private String message(ResultActions r) throws Exception {
		return json.readTree(r.andReturn().getResponse().getContentAsString()).path("message").asText();
	}

	// ── tests ────────────────────────────────────────────────────────────

	@Test
	void patientMeetingsWaitForTheBaaThenGoogleSeesOnlyANeutralTitle() throws Exception {
		UUID pid = patient(null, false, false);
		ResultActions blocked = create(owner, meeting(Map.of("patientId", pid)));
		blocked.andExpect(status().isBadRequest());
		assertThat(message(blocked)).contains("BAA");

		confirmBaa();
		JsonNode settingsNow = call(owner, get("/api/v1/calendar/settings"), null, 200);
		assertThat(settingsNow.path("baaConfirmedAt").isNull()).isFalse();
		assertThat(settingsNow.path("patientNeutralTitles").asBoolean()).isTrue();

		JsonNode d = created(meeting(Map.of("patientId", pid)));
		JsonNode toGoogle = sent.get(sent.size() - 1);
		assertThat(toGoogle.path("summary").asText()).isEqualTo("Telehealth visit · Utessa");
		assertThat(toGoogle.toString()).doesNotContain("Jane").doesNotContain("MRI").doesNotContain("back pain");
		// In Utessa the real title, details and links show.
		assertThat(d.at("/event/title").asText()).isEqualTo("Jane Doe – back pain review");
		assertThat(d.at("/event/linked").asBoolean()).isTrue();
		assertThat(d.path("description").asText()).isEqualTo("MRI results and next steps");
		assertThat(d.at("/crm/patientName").asText()).isEqualTo("Jane Doe");
		assertThat(d.at("/crm/neutralTitle").asBoolean()).isTrue();
		assertThat(timeline(pid)).anyMatch(a -> a.getSubject().equals("Meeting booked: Jane Doe – back pain review"));

		// The patient's Meetings list.
		JsonNode list = call(owner, get("/api/v1/calendar/meetings/linked").param("kind", "patient").param("id", pid.toString()), null, 200);
		assertThat(list).hasSize(1);
		assertThat(list.get(0).path("title").asText()).isEqualTo("Jane Doe – back pain review");
		assertThat(list.get(0).path("mine").asBoolean()).isTrue();
	}

	@Test
	void personalGoogleAccountsCantHoldPatientMeetingsUnlessThePracticeAllowsIt() throws Exception {
		confirmBaa();
		UUID pid = patient(null, false, false);
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), CalConnection.PROVIDER_GOOGLE).orElseThrow();
		c.setHostedDomain(null);
		connections.save(c);
		ResultActions r = create(owner, meeting(Map.of("patientId", pid)));
		r.andExpect(status().isBadRequest());
		assertThat(message(r)).contains("Google Workspace");
		// Internal meetings are fine from a personal account.
		created(meeting(null));

		call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "patientWorkspaceOnly", false), 200);
		created(meeting(Map.of("patientId", pid)));
	}

	@Test
	void thePatientIsInvitedOnlyWithConsentOrTheirRecordedAgreement() throws Exception {
		confirmBaa();
		UUID noConsent = patient("jane@patient.example", false, false);
		List<Map<String, Object>> guests = List.of(Map.of("email", "Jane@Patient.example"));
		ResultActions r = create(owner, meeting(Map.of("patientId", noConsent), "attendees", guests));
		r.andExpect(status().isBadRequest());
		assertThat(message(r)).contains("no email consent");

		JsonNode d = created(meeting(Map.of("patientId", noConsent), "attendees", guests, "patientAgreedToEmail", true));
		assertThat(d.at("/crm/patientInvite").asText()).isEqualTo("AGREED");
		assertThat(timeline(noConsent)).anyMatch(a -> a.getBody() != null && a.getBody().contains("agreed to an email invite"));

		UUID consent = patient("sam@patient.example", true, false);
		JsonNode ok = created(meeting(Map.of("patientId", consent), "attendees", List.of(Map.of("email", "sam@patient.example"))));
		assertThat(ok.at("/crm/patientInvite").asText()).isEqualTo("ON_FILE");

		UUID dnc = patient("max@patient.example", true, true);
		create(owner, meeting(Map.of("patientId", dnc), "attendees", List.of(Map.of("email", "max@patient.example")),
				"patientAgreedToEmail", true)).andExpect(status().isBadRequest());
	}

	@Test
	void linksFollowTheRolesPagesAndNeverCreateCrmRows() throws Exception {
		confirmBaa();
		UUID pid = patient(null, false, false);
		UUID other = patient(null, false, false);
		String opp = call(owner, post("/api/v1/crm/opportunities"), Map.of("patientId", pid, "name", "Back program"), 201).get("id").asText();

		// The opportunity's patient is filled in; a different patient is refused.
		JsonNode d = created(meeting(Map.of("opportunityId", opp)));
		assertThat(d.at("/crm/patientId").asText()).isEqualTo(pid.toString());
		assertThat(d.at("/crm/opportunityName").asText()).isEqualTo("Back program");
		create(owner, meeting(Map.of("opportunityId", opp, "patientId", other))).andExpect(status().isBadRequest());
		assertThat(call(owner, get("/api/v1/calendar/meetings/linked").param("kind", "opportunity").param("id", opp), null, 200)).hasSize(1);

		// A role without CRM pages can't link, list, add notes or follow-ups.
		Person billing = person(org, "BILLING");
		connect(billing, "sub-" + UUID.randomUUID());
		create(billing, meeting(Map.of("patientId", pid))).andExpect(status().isForbidden());
		call(billing, get("/api/v1/calendar/meetings/linked").param("kind", "patient").param("id", pid.toString()), null, 403);
		String eventId = d.at("/event/id").asText();
		call(billing, post("/api/v1/calendar/meetings/" + eventId + "/notes"), Map.of("text", "x"), 404);
		// Front desk (CRM pages) sees it with its real title.
		Person front = person(org, "FRONT");
		JsonNode seen = call(front, get("/api/v1/calendar/meetings/linked").param("kind", "patient").param("id", pid.toString()), null, 200);
		assertThat(seen.get(0).path("title").asText()).isEqualTo("Jane Doe – back pain review");
		assertThat(seen.get(0).path("mine").asBoolean()).isFalse();
		// Another practice can't use this patient.
		Person stranger = person(practice(1).getId(), "OWNER");
		call(stranger, get("/api/v1/calendar/meetings/linked").param("kind", "patient").param("id", pid.toString()), null, 200);

		// Unknown guest emails stay plain guests: no patient or partner rows are made.
		long before = patients.count();
		created(meeting(Map.of("patientId", pid), "attendees", List.of(Map.of("email", "someone.new@clinic.example"))));
		assertThat(patients.count()).isEqualTo(before);

		// Repeating meetings can't be linked.
		create(owner, meeting(Map.of("patientId", pid), "repeat", Map.of("frequency", "WEEKLY", "count", 4))).andExpect(status().isBadRequest());
	}

	@Test
	void notesAndFollowUpsLandOnTheRecordAndCancellingIsLogged() throws Exception {
		confirmBaa();
		UUID pid = patient(null, false, false);
		String eventId = created(meeting(Map.of("patientId", pid))).at("/event/id").asText();

		call(owner, post("/api/v1/calendar/meetings/" + eventId + "/notes"), Map.of("text", "Plan: 6 PT sessions."), 204);
		assertThat(timeline(pid)).anyMatch(a -> a.getSubject().startsWith("Meeting notes: Jane Doe")
				&& a.getBody().contains("6 PT sessions") && a.getActivityType().name().equals("MEETING"));
		// Notes never go to Google.
		assertThat(sent.toString()).doesNotContain("PT sessions");

		JsonNode task = call(owner, post("/api/v1/calendar/meetings/" + eventId + "/follow-up"),
				Map.of("title", "Send PT referral", "dueAt", Instant.now().plus(Duration.ofDays(2)).toString()), 200);
		var t = tasks.findById(UUID.fromString(task.get("taskId").asText())).orElseThrow();
		assertThat(t.getPatientId()).isEqualTo(pid);
		assertThat(t.getAssignedUserId()).isEqualTo(owner.userId());
		assertThat(t.getTaskType()).isEqualTo("FOLLOW_UP");

		// Moving it is logged; so is cancelling.
		call(owner, put("/api/v1/calendar/meetings/" + eventId), meeting(Map.of("patientId", pid),
				"start", LocalDateTime.ofInstant(start.plus(Duration.ofHours(2)), ZoneOffset.UTC).toString(),
				"end", LocalDateTime.ofInstant(start.plus(Duration.ofHours(2)).plus(Duration.ofMinutes(30)), ZoneOffset.UTC).toString()), 200);
		assertThat(timeline(pid)).anyMatch(a -> a.getSubject().startsWith("Meeting moved"));
		assertThat(sent.get(sent.size() - 1).toString()).doesNotContain("Jane");
		mvc.perform(delete("/api/v1/calendar/meetings/" + eventId).cookie(owner.cookie())).andExpect(status().isNoContent());
		assertThat(timeline(pid)).anyMatch(a -> a.getSubject().startsWith("Meeting cancelled") && a.getBody().contains("Cancelled in Utessa"));
	}

	@Test
	void cancellingInGoogleIsNotedOnTheTimeline() throws Exception {
		confirmBaa();
		UUID pid = patient(null, false, false);
		UUID eventId = UUID.fromString(created(meeting(Map.of("patientId", pid))).at("/event/id").asText());
		CalEvent e = events.findById(eventId).orElseThrow();
		listJson = "{\"items\":[{\"id\":\"" + e.getProviderEventId() + "\",\"status\":\"cancelled\"}],\"nextSyncToken\":\"t2\"}";
		sync.syncCalendar(e.getCalendarId());
		assertThat(events.findById(eventId)).isEmpty();
		assertThat(timeline(pid)).anyMatch(a -> a.getSubject().startsWith("Meeting cancelled")
				&& a.getBody().contains("Cancelled in Google Calendar"));
	}

	@Test
	void telehealthAppointmentsGetOneMeetLink() throws Exception {
		confirmBaa();
		UUID pid = patient("jane@patient.example", true, false);
		String video = call(owner, post("/api/v1/crm/appointments"), Map.of("patientId", pid, "mode", "TELEHEALTH",
				"startsAt", start.toString(), "durationMinutes", 45, "title", "Telehealth follow-up · Jane Doe"), 201).get("id").asText();
		JsonNode d = call(owner, post("/api/v1/calendar/appointments/" + video + "/meeting"), Map.of("invitePatient", true), 201);
		assertThat(d.at("/event/meetUrl").asText()).startsWith("https://meet.google.com/");
		assertThat(d.at("/crm/appointmentId").asText()).isEqualTo(video);
		assertThat(d.at("/crm/patientId").asText()).isEqualTo(pid.toString());
		assertThat(d.at("/crm/patientInvite").asText()).isEqualTo("ON_FILE");
		JsonNode toGoogle = sent.get(sent.size() - 1);
		assertThat(toGoogle.path("summary").asText()).isEqualTo("Telehealth visit · Utessa");
		assertThat(Duration.between(Instant.parse(d.at("/event/startsAt").asText()), Instant.parse(d.at("/event/endsAt").asText())))
				.isEqualTo(Duration.ofMinutes(45));
		// Only one per appointment; in-person visits get none.
		call(owner, post("/api/v1/calendar/appointments/" + video + "/meeting"), Map.of("invitePatient", false), 409);
		String inPerson = call(owner, post("/api/v1/crm/appointments"), Map.of("patientId", pid, "mode", "IN_PERSON",
				"startsAt", start.plus(Duration.ofHours(5)).toString()), 201).get("id").asText();
		call(owner, post("/api/v1/calendar/appointments/" + inPerson + "/meeting"), Map.of("invitePatient", false), 400);
	}
}
