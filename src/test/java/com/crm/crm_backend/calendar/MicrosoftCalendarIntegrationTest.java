package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.calendar.application.MicrosoftClient;
import com.crm.crm_backend.calendar.application.MicrosoftClient.MicrosoftApiException;
import com.crm.crm_backend.calendar.application.MicrosoftSyncJob;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Phase 8: Microsoft 365 / Outlook calendars with Teams links. Connect through the signed popup, read calendars and
 * events into the same views, make meetings with a Teams link, keep the team meeting type, cancel, and the practice
 * switch. Patient meetings and AI notes stay Google-only. Microsoft Graph is mocked.
 */
@TestPropertySource(properties = {
		"microsoft.enabled=true",
		"microsoft.client-id=ms-test-client",
		"microsoft.client-secret=ms-test-secret"
})
class MicrosoftCalendarIntegrationTest extends GoogleCalendarTestBase {

	@MockitoBean
	MicrosoftClient ms;
	@org.springframework.beans.factory.annotation.Autowired
	MicrosoftSyncJob syncJob;

	record Sent(String method, String path, JsonNode body) {
	}

	final List<Sent> sent = new ArrayList<>();
	final Instant start = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2));
	volatile String viewJson;
	Person colleague;

	@BeforeEach
	void fakeMicrosoft() throws Exception {
		reset(ms);
		colleague = person(org, "CLINICAL");
		viewJson = """
				{"value":[
				 {"id":"AAMk-1","subject":"Vendor call","isAllDay":false,"isCancelled":false,
				  "start":{"dateTime":"%s","timeZone":"UTC"},"end":{"dateTime":"%s","timeZone":"UTC"},
				  "organizer":{"emailAddress":{"name":"Ann","address":"ann@vendor.example"}},"isOrganizer":false,
				  "responseStatus":{"response":"tentativelyAccepted"},"onlineMeeting":{"joinUrl":"https://teams.microsoft.com/l/meetup-join/abc"},
				  "isOnlineMeeting":true,"iCalUId":"ical-1","changeKey":"ck1","webLink":"https://outlook.office.com/x",
				  "attendees":[{"emailAddress":{"address":"pat@practice365.example","name":"Pat"},"type":"required","status":{"response":"tentativelyAccepted"}}]},
				 {"id":"AAMk-2","subject":"Team sync","isAllDay":false,
				  "start":{"dateTime":"%s","timeZone":"UTC"},"end":{"dateTime":"%s","timeZone":"UTC"},
				  "organizer":{"emailAddress":{"name":"Pat","address":"pat@practice365.example"}},"isOrganizer":true,
				  "responseStatus":{"response":"organizer"},"changeKey":"ck2",
				  "singleValueExtendedProperties":[{"id":"String {6d3a5b8e-2c1f-4f7a-9b0e-5a1c3e7d9f21} Name utessaKind","value":"TEAM"}]}
				]}""".formatted(utc(start), utc(start.plus(Duration.ofMinutes(30))), utc(start.plus(Duration.ofHours(2))),
				utc(start.plus(Duration.ofHours(3))));
		when(ms.graphGet(anyString(), anyString())).thenAnswer(inv -> {
			String path = inv.getArgument(1);
			if (path.startsWith("/me/calendars?")) {
				return json.readTree("""
						{"value":[{"id":"cal-main","name":"Calendar","hexColor":"#2F6FDE","isDefaultCalendar":true,"canEdit":true,
						  "owner":{"address":"pat@practice365.example"}},
						 {"id":"cal-shared","name":"Holidays","isDefaultCalendar":false,"canEdit":false}]}""");
			}
			if (path.contains("/calendarView?")) {
				return json.readTree(viewJson);
			}
			throw new MicrosoftApiException(404, "Not found", "ErrorItemNotFound");
		});
		when(ms.graphSend(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
			Sent s = new Sent(inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
			sent.add(s);
			if ("POST".equals(s.method()) && s.path().endsWith("/events")) {
				ObjectNode e = s.body().deepCopy();
				e.put("id", "AAMk-new-" + sent.size());
				e.put("changeKey", "ck-new");
				e.put("isOrganizer", true);
				e.putObject("organizer").putObject("emailAddress").put("address", "pat@practice365.example").put("name", "Pat");
				e.putObject("responseStatus").put("response", "organizer");
				if (s.body().path("isOnlineMeeting").asBoolean()) {
					e.putObject("onlineMeeting").put("joinUrl", "https://teams.microsoft.com/l/meetup-join/new");
				}
				return e;
			}
			if ("PATCH".equals(s.method())) {
				ObjectNode e = s.body().deepCopy();
				e.put("id", s.path().substring(s.path().lastIndexOf('/') + 1));
				e.put("changeKey", "ck-patched");
				e.put("isOrganizer", true);
				e.putObject("organizer").putObject("emailAddress").put("address", "pat@practice365.example");
				return e;
			}
			return json.createObjectNode();
		});
	}

	static String utc(Instant at) {
		return LocalDateTime.ofInstant(at, ZoneOffset.UTC).toString();
	}

	JsonNode call(Person who, MockHttpServletRequestBuilder req, Object body, int expected) throws Exception {
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
		}
		String out = mvc.perform(req.cookie(who.cookie())).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
		return out.isBlank() ? null : json.readTree(out);
	}

	String connectMicrosoft(Person who) throws Exception {
		Map<String, Object> claims = Map.of("oid", "oid-" + who.userId(), "preferred_username", "Pat@Practice365.example",
				"name", "Pat Provider", "tid", "tenant-1");
		when(ms.exchangeCode("ms-code")).thenReturn(json.readTree(json.writeValueAsString(Map.of(
				"access_token", "ms-access", "refresh_token", "ms-refresh", "expires_in", 3600,
				"scope", "openid email profile offline_access User.Read Calendars.ReadWrite", "id_token", idToken(claims)))));
		when(ms.authorizeUrl(anyString(), anyString())).thenReturn("https://login.microsoftonline.com/common/oauth2/v2.0/authorize?x");
		call(who, get("/api/v1/calendar/microsoft/oauth/url"), null, 200);
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(ms, atLeastOnce()).authorizeUrl(state.capture(), eq(who.email()));
		return mvc.perform(get("/api/v1/calendar/microsoft/oauth/callback").param("code", "ms-code").param("state", state.getValue()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}

	UUID mainCalendar(Person who) throws Exception {
		JsonNode cals = call(who, get("/api/v1/calendar/microsoft/calendars"), null, 200);
		for (JsonNode c : cals) {
			if (c.path("primary").asBoolean()) {
				return UUID.fromString(c.path("id").asText());
			}
		}
		throw new AssertionError("no main calendar");
	}

	Map<String, Object> meeting(UUID calendarId, String kind, List<String> guests, Object... extra) {
		Map<String, Object> m = new HashMap<>(Map.of(
				"calendarId", calendarId.toString(), "title", "Staff huddle",
				"start", LocalDateTime.ofInstant(start, ZoneOffset.UTC).toString(),
				"end", LocalDateTime.ofInstant(start.plus(Duration.ofMinutes(30)), ZoneOffset.UTC).toString(),
				"timeZone", "UTC", "meet", true,
				"attendees", guests.stream().map(g -> Map.of("email", g)).toList()));
		if (kind != null) {
			m.put("kind", kind);
		}
		for (int i = 0; i + 1 < extra.length; i += 2) {
			m.put((String) extra[i], extra[i + 1]);
		}
		return m;
	}

	// ── tests ────────────────────────────────────────────────────────────

	@Test
	void connectingReadsTheCalendarsAndTheStateMustBeSigned() throws Exception {
		JsonNode before = call(owner, get("/api/v1/calendar/microsoft/status"), null, 200);
		assertThat(before.path("configured").asBoolean()).isTrue();
		assertThat(before.path("connected").asBoolean()).isFalse();

		String page = connectMicrosoft(owner);
		assertThat(page).contains("utessa-microsoft").contains("Outlook Calendar is connected as pat@practice365.example");
		JsonNode st = call(owner, get("/api/v1/calendar/microsoft/status"), null, 200);
		assertThat(st.path("connected").asBoolean()).isTrue();
		assertThat(st.path("accountEmail").asText()).isEqualTo("pat@practice365.example");
		JsonNode cals = call(owner, get("/api/v1/calendar/microsoft/calendars"), null, 200);
		assertThat(cals).hasSize(2);
		assertThat(cals).anyMatch(c -> c.path("primary").asBoolean() && c.path("shown").asBoolean() && c.path("accessRole").asText().equals("owner"));
		assertThat(cals).anyMatch(c -> !c.path("primary").asBoolean() && !c.path("shown").asBoolean() && c.path("accessRole").asText().equals("reader"));
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "MICROSOFT").orElseThrow();
		assertThat(c.getAccessTokenEnc()).doesNotContain("ms-access");
		assertThat(cipher.decrypt(c.getRefreshTokenEnc())).isEqualTo("ms-refresh");

		// A forged state is refused.
		String forged = mvc.perform(get("/api/v1/calendar/microsoft/oauth/callback").param("code", "x").param("state", "nope"))
				.andReturn().getResponse().getContentAsString();
		assertThat(forged).contains("not valid");
		// Google's state can't be replayed here either (different purpose).
		String googleState = cipher.sign(String.join("|", "gcal", org.toString(), owner.userId().toString(),
				String.valueOf(Instant.now().getEpochSecond() + 300), "00"));
		assertThat(mvc.perform(get("/api/v1/calendar/microsoft/oauth/callback").param("code", "x").param("state", googleState))
				.andReturn().getResponse().getContentAsString()).contains("not valid");
	}

	@Test
	void outlookEventsShowInTheSameViewsWithTeamsLinksAndTheirType() throws Exception {
		connectMicrosoft(owner);
		JsonNode summary = call(owner, post("/api/v1/calendar/microsoft/sync"), null, 200);
		assertThat(summary.path("changed").asInt()).isEqualTo(2);

		JsonNode list = call(owner, get("/api/v1/calendar/events?from=" + start.minus(Duration.ofDays(1)) + "&to=" + start.plus(Duration.ofDays(1))), null, 200);
		assertThat(list).hasSize(2);
		JsonNode vendor = list.get(0);
		assertThat(vendor.path("provider").asText()).isEqualTo("MICROSOFT");
		assertThat(vendor.path("meetUrl").asText()).startsWith("https://teams.microsoft.com/");
		assertThat(vendor.path("myResponse").asText()).isEqualTo("tentative");
		assertThat(vendor.path("canEdit").asBoolean()).isFalse();
		assertThat(list.get(1).path("kind").asText()).isEqualTo("TEAM");
		assertThat(list.get(1).path("canEdit").asBoolean()).isTrue();

		JsonNode detail = call(owner, get("/api/v1/calendar/events/" + vendor.path("id").asText()), null, 200);
		assertThat(detail.path("attendees")).anyMatch(a -> a.path("self").asBoolean());

		// An event gone from Outlook is removed on the next sync (the job does the same).
		viewJson = "{\"value\":[]}";
		connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "MICROSOFT").orElseThrow();
		call(owner, post("/api/v1/calendar/microsoft/sync?maxAgeSeconds=0"), null, 200);
		syncJob.runOnce(Instant.now().plus(Duration.ofHours(1)));
		assertThat(call(owner, get("/api/v1/calendar/events?from=" + start.minus(Duration.ofDays(1)) + "&to=" + start.plus(Duration.ofDays(1))), null, 200)).isEmpty();

		// Nobody else sees these events.
		assertThat(call(colleague, get("/api/v1/calendar/events?from=" + start.minus(Duration.ofDays(1)) + "&to=" + start.plus(Duration.ofDays(1))), null, 200)).isEmpty();
	}

	@Test
	void aMeetingInOutlookGetsATeamsLinkKeepsItsTypeAndCanBeCancelled() throws Exception {
		connectMicrosoft(owner);
		UUID cal = mainCalendar(owner);
		JsonNode d = call(owner, post("/api/v1/calendar/meetings"), meeting(cal, "TEAM", List.of(colleague.email())), 201);
		assertThat(d.at("/event/provider").asText()).isEqualTo("MICROSOFT");
		assertThat(d.at("/event/meetUrl").asText()).startsWith("https://teams.microsoft.com/");
		assertThat(d.at("/event/kind").asText()).isEqualTo("TEAM");
		Sent create = sent.get(0);
		assertThat(create.path()).isEqualTo("/me/calendars/cal-main/events");
		assertThat(create.body().path("isOnlineMeeting").asBoolean()).isTrue();
		assertThat(create.body().path("onlineMeetingProvider").asText()).isEqualTo("teamsForBusiness");
		assertThat(create.body().path("transactionId").asText()).isNotBlank();
		assertThat(create.body().at("/start/timeZone").asText()).isEqualTo("UTC");
		assertThat(create.body().path("singleValueExtendedProperties").toString()).contains("utessaKind").contains("TEAM");
		assertThat(create.body().path("attendees").toString()).contains(colleague.email());

		// The team rules apply to Outlook too.
		call(owner, post("/api/v1/calendar/meetings"), meeting(cal, "TEAM", List.of("x@outside.example")), 400);
		// Patient meetings and AI notes stay Google-only.
		UUID patient = UUID.fromString(call(owner, post("/api/v1/crm/patients"), Map.of("firstName", "Jane", "lastName", "Doe"), 201).get("id").asText());
		JsonNode refused = call(owner, post("/api/v1/calendar/meetings"), meeting(cal, null, List.of(), "links", Map.of("patientId", patient.toString())), 400);
		assertThat(refused.path("message").asText()).contains("Google calendar only");

		// Team list shows it to the invited colleague.
		JsonNode theirs = call(colleague, get("/api/v1/calendar/meetings/team?from=" + Instant.now() + "&to=" + start.plus(Duration.ofDays(1))), null, 200);
		assertThat(theirs).anyMatch(m -> m.path("provider").asText().equals("MICROSOFT") && m.path("meetUrl").asText().contains("teams"));

		// Change and cancel go to Outlook (guests get Outlook's cancellation).
		String id = d.at("/event/id").asText();
		Map<String, Object> change = meeting(cal, "TEAM", List.of(colleague.email()));
		change.put("title", "Staff huddle (moved)");
		JsonNode changed = call(owner, put("/api/v1/calendar/meetings/" + id), change, 200);
		assertThat(changed.at("/event/title").asText()).isEqualTo("Staff huddle (moved)");
		assertThat(sent).anyMatch(s -> s.method().equals("PATCH") && s.path().startsWith("/me/events/AAMk-new-"));
		mvc.perform(delete("/api/v1/calendar/meetings/" + id).cookie(owner.cookie())).andExpect(status().isNoContent());
		assertThat(sent).anyMatch(s -> s.method().equals("POST") && s.path().endsWith("/cancel"));
		call(owner, get("/api/v1/calendar/events/" + id), null, 404);
	}

	@Test
	void turningMicrosoftOffDisconnectsEveryone() throws Exception {
		connectMicrosoft(owner);
		JsonNode s = call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "microsoftEnabled", false), 200);
		assertThat(s.path("microsoftEnabled").asBoolean()).isFalse();
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "MICROSOFT")).isEmpty();
		ResultActions r = mvc.perform(get("/api/v1/calendar/microsoft/oauth/url").cookie(owner.cookie()));
		r.andExpect(status().isForbidden());
		// Google is untouched by the Microsoft switch.
		assertThat(call(owner, get("/api/v1/calendar/google/status"), null, 200).path("allowed").asBoolean()).isTrue();
	}

	@Test
	void anExpiredMicrosoftSignInAsksToReconnect() throws Exception {
		connectMicrosoft(owner);
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "MICROSOFT").orElseThrow();
		c.setAccessExpiresAt(Instant.now().minusSeconds(10));
		connections.save(c);
		when(ms.refresh("ms-refresh")).thenThrow(new MicrosoftApiException(400, "AADSTS700082: expired", "invalid_grant"));
		call(owner, post("/api/v1/calendar/microsoft/sync"), null, 200);
		JsonNode st = call(owner, get("/api/v1/calendar/microsoft/status"), null, 200);
		assertThat(st.path("status").asText()).isEqualTo("NEEDS_RECONNECT");
		JsonNode bell = call(owner, get("/api/v1/calendar/google/alerts"), null, 200);
		assertThat(bell).anyMatch(a -> a.path("kind").asText().equals("RECONNECT") && a.path("title").asText().startsWith("Outlook"));
	}
}
