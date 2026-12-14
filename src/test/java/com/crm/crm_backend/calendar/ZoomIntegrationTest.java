package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.crm.crm_backend.calendar.application.ZoomClient;
import com.crm.crm_backend.calendar.application.ZoomClient.ZoomApiException;
import com.crm.crm_backend.calendar.application.ZoomLinks;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.crm.crm_backend.calendar.domain.CalEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Phase 8: Zoom links. Connect through the signed popup, make a Google meeting with a Zoom link (in the invite
 * details, no Meet), move it (the Zoom meeting moves too), switch back to no Zoom (the Zoom meeting is deleted),
 * cancel, read Zoom links from synced invites, refuse patient meetings and AI notes, the practice switch and the
 * reconnect alert. Zoom and Google are mocked.
 */
@TestPropertySource(properties = {
		"zoom.enabled=true",
		"zoom.client-id=zoom-test-client",
		"zoom.client-secret=zoom-test-secret",
		"zoom.webhook-secret-token=zoom-webhook-secret"
})
class ZoomIntegrationTest extends GoogleMeetingFakeTestBase {

	static final String JOIN = "https://us02web.zoom.us/j/85746065432?pwd=abc123";

	@MockitoBean
	ZoomClient zoom;

	record Sent(String method, String path, JsonNode body) {
	}

	final List<Sent> zoomSent = new ArrayList<>();

	@BeforeEach
	void fakeZoom() throws Exception {
		reset(zoom);
		when(zoom.authorizeUrl(anyString())).thenReturn("https://zoom.us/oauth/authorize?x");
		when(zoom.exchangeCode("zoom-code")).thenReturn(json.readTree(
				"{\"access_token\":\"zoom-access\",\"refresh_token\":\"zoom-refresh\",\"expires_in\":3600,\"scope\":\"meeting:write\"}"));
		when(zoom.api(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
			Sent s = new Sent(inv.getArgument(1), inv.getArgument(2), inv.getArgument(3));
			if ("GET".equals(s.method()) && s.path().equals("/users/me")) {
				return json.readTree("{\"id\":\"zu-1\",\"email\":\"Dana@Zoom.example\",\"first_name\":\"Dana\",\"last_name\":\"Lee\",\"account_id\":\"acc-1\",\"timezone\":\"UTC\"}");
			}
			zoomSent.add(s);
			if ("POST".equals(s.method())) {
				return json.readTree("{\"id\":85746065432,\"join_url\":\"" + JOIN + "\",\"password\":\"abc123\"}");
			}
			return json.createObjectNode();
		});
	}

	String connectZoom(Person who) throws Exception {
		call(who, get("/api/v1/calendar/zoom/oauth/url"), null, 200);
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(zoom, atLeastOnce()).authorizeUrl(state.capture());
		return callback(state.getValue());
	}

	String callback(String state) throws Exception {
		return mvc.perform(get("/api/v1/calendar/zoom/oauth/callback").param("code", "zoom-code").param("state", state))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}

	ObjectNode googleCopy(String eventId) {
		CalEvent e = events.findById(UUID.fromString(eventId)).orElseThrow();
		return store.get(e.getProviderEventId());
	}

	@Test
	void connectsWithASignedStateOnly() throws Exception {
		JsonNode st = call(owner, get("/api/v1/calendar/zoom/status"), null, 200);
		assertThat(st.path("configured").asBoolean()).isTrue();
		assertThat(st.path("connected").asBoolean()).isFalse();

		// A made-up state, and a state signed for another provider, are refused.
		assertThat(callback("not-signed")).contains("not valid");
		String msState = cipher.sign(String.join("|", "mcal", org.toString(), owner.userId().toString(),
				String.valueOf(Instant.now().getEpochSecond() + 600), "abc"));
		assertThat(callback(msState)).contains("not valid");
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "ZOOM")).isEmpty();

		assertThat(connectZoom(owner)).contains("Zoom is connected as dana@zoom.example").contains("utessa-zoom");
		st = call(owner, get("/api/v1/calendar/zoom/status"), null, 200);
		assertThat(st.path("connected").asBoolean()).isTrue();
		assertThat(st.path("accountEmail").asText()).isEqualTo("dana@zoom.example");
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "ZOOM").orElseThrow();
		assertThat(c.getRefreshTokenEnc()).isNotEqualTo("zoom-refresh");

		// Zoom has no calendars: the people list on the settings page shows it with its provider.
		JsonNode s = call(owner, get("/api/v1/calendar/settings"), null, 200);
		assertThat(s.path("zoomConfigured").asBoolean()).isTrue();
		assertThat(s.path("people")).anyMatch(p -> p.path("provider").asText().equals("ZOOM"));

		call(owner, post("/api/v1/calendar/zoom/disconnect"), null, 204);
		verify(zoom).revoke("zoom-refresh");
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "ZOOM")).isEmpty();
	}

	@Test
	void aGoogleMeetingCarriesAZoomLinkAndKeepsItInStep() throws Exception {
		// Without a Zoom connection the choice is refused.
		assertThat(message(create(owner, meeting("TEAM", List.of(colleague.email()), "zoom", true)))).contains("Connect your Zoom");
		connectZoom(owner);

		JsonNode d = created(meeting("TEAM", List.of(colleague.email()), "zoom", true, "description", "Agenda: rota"));
		String id = d.path("event").path("id").asText();
		assertThat(d.path("event").path("meetUrl").asText()).isEqualTo(JOIN);
		assertThat(d.path("event").path("video").asText()).isEqualTo("ZOOM");
		// The block is shown as the Join button, not in the details.
		assertThat(d.path("description").asText()).isEqualTo("Agenda: rota");

		Sent made = zoomSent.get(0);
		assertThat(made.path()).isEqualTo("/users/me/meetings");
		assertThat(made.body().path("type").asInt()).isEqualTo(2);
		assertThat(made.body().path("duration").asInt()).isEqualTo(30);
		assertThat(made.body().path("settings").path("waiting_room").asBoolean()).isTrue();

		// Google gets the link in the details and no Meet request.
		ObjectNode g = googleCopy(id);
		assertThat(g.path("description").asText()).contains("Agenda: rota").contains(ZoomLinks.MARKER).contains(JOIN)
				.contains("857 4606 5432").contains("abc123");
		assertThat(g.has("hangoutLink")).isFalse();
		assertThat(g.path("conferenceData").path("createRequest").isMissingNode()).isTrue();
		CalEvent e = events.findById(UUID.fromString(id)).orElseThrow();
		assertThat(e.getZoomMeetingId()).isEqualTo("85746065432");
		assertThat(e.getMeetUrl()).isNull();

		// The team list and the guests' view show the Zoom link.
		JsonNode team = teamList(owner, null);
		assertThat(team).anyMatch(m -> m.path("meetUrl").asText().equals(JOIN));

		// Moving it moves the Zoom meeting; the Zoom block stays in the invite.
		Map<String, Object> change = meeting("TEAM", List.of(colleague.email()), "description", "Agenda: rota v2",
				"start", LocalDateTime.ofInstant(start.plus(Duration.ofHours(1)), ZoneOffset.UTC).toString(),
				"end", LocalDateTime.ofInstant(start.plus(Duration.ofMinutes(105)), ZoneOffset.UTC).toString());
		change.put("meet", false);
		JsonNode moved = call(owner, put("/api/v1/calendar/meetings/" + id), change, 200);
		assertThat(moved.path("event").path("video").asText()).isEqualTo("ZOOM");
		Sent patch = zoomSent.get(zoomSent.size() - 1);
		assertThat(patch.method()).isEqualTo("PATCH");
		assertThat(patch.path()).isEqualTo("/meetings/85746065432");
		assertThat(patch.body().path("duration").asInt()).isEqualTo(45);
		assertThat(googleCopy(id).path("description").asText()).contains("Agenda: rota v2").contains(JOIN);
		assertThat(googleCopy(id).path("description").asText()).containsOnlyOnce(ZoomLinks.MARKER);

		// Sync reads the link back from Google and keeps Utessa's Zoom meeting id.
		ObjectNode copy = googleCopy(id).deepCopy();
		listJson = json.writeValueAsString(Map.of("items", List.of(copy), "nextSyncToken", "t2"));
		call(owner, post("/api/v1/calendar/google/sync"), null, 200);
		e = events.findById(UUID.fromString(id)).orElseThrow();
		assertThat(e.getZoomUrl()).isEqualTo(JOIN);
		assertThat(e.getZoomMeetingId()).isEqualTo("85746065432");
		assertThat(e.isMeetWanted()).isFalse();

		// Switching Zoom off deletes the Zoom meeting and removes the block.
		change.put("zoom", false);
		JsonNode plain = call(owner, put("/api/v1/calendar/meetings/" + id), change, 200);
		assertThat(plain.path("event").path("video").isNull()).isTrue();
		assertThat(zoomSent).anyMatch(s -> s.method().equals("DELETE") && s.path().equals("/meetings/85746065432"));
		assertThat(googleCopy(id).path("description").asText()).doesNotContain("zoom.us");
		assertThat(events.findById(UUID.fromString(id)).orElseThrow().getZoomMeetingId()).isNull();
	}

	@Test
	void cancellingDeletesTheZoomMeeting() throws Exception {
		connectZoom(owner);
		String id = created(meeting(null, List.of("guest@outside.example"), "zoom", true)).path("event").path("id").asText();
		zoomSent.clear();
		mvc.perform(delete("/api/v1/calendar/meetings/" + id).cookie(owner.cookie())).andExpect(status().isNoContent());
		assertThat(zoomSent).anyMatch(s -> s.method().equals("DELETE") && s.path().equals("/meetings/85746065432"));

		// Gone at Zoom already: cancelling still works.
		String id2 = created(meeting(null, List.of("guest@outside.example"), "zoom", true)).path("event").path("id").asText();
		when(zoom.api(anyString(), eq("DELETE"), anyString(), isNull())).thenThrow(new ZoomApiException(404, "Meeting does not exist", "3001"));
		mvc.perform(delete("/api/v1/calendar/meetings/" + id2).cookie(owner.cookie())).andExpect(status().isNoContent());
	}

	@Test
	void zoomLinksInOtherInvitesAreShownButNotChanged() throws Exception {
		listJson = """
				{"items":[{"id":"ext-zoom","status":"confirmed","summary":"Vendor demo","etag":"\\"x1\\"",
				 "start":{"dateTime":"%s"},"end":{"dateTime":"%s"},
				 "location":"https://us06web.zoom.us/j/91234567890?pwd=zz",
				 "organizer":{"email":"ann@vendor.example"}}],"nextSyncToken":"t9"}"""
				.formatted(start.toString(), start.plus(Duration.ofMinutes(30)).toString());
		call(owner, post("/api/v1/calendar/google/sync"), null, 200);
		CalEvent e = events.findAll().stream().filter(x -> org.equals(x.getOrganizationId()) && "ext-zoom".equals(x.getProviderEventId())).findFirst().orElseThrow();
		assertThat(e.getZoomUrl()).isEqualTo("https://us06web.zoom.us/j/91234567890?pwd=zz");
		assertThat(e.getZoomMeetingId()).isNull();
		assertThat(e.isMeetWanted()).isFalse();
		JsonNode d = call(owner, get("/api/v1/calendar/events/" + e.getId()), null, 200);
		assertThat(d.path("event").path("video").asText()).isEqualTo("ZOOM");
		assertThat(d.path("event").path("meetUrl").asText()).contains("zoom.us/j/91234567890");
	}

	@Test
	void patientMeetingsAndAiNotesStayOnGoogleMeet() throws Exception {
		connectZoom(owner);
		Map<String, Object> patient = meeting(null, List.of(), "zoom", true,
				"links", Map.of("patientId", UUID.randomUUID().toString()));
		assertThat(message(create(owner, patient))).contains("can't be linked to patients");
		assertThat(message(create(owner, meeting("TEAM", List.of(colleague.email()), "zoom", true, "aiNotes", true))))
				.contains("AI meeting notes need Google Meet");
		verify(zoom, never()).api(anyString(), eq("POST"), anyString(), any());
	}

	@Test
	void aFailedCalendarSaveDeletesTheNewZoomMeeting() throws Exception {
		connectZoom(owner);
		Map<String, Object> bad = meeting("TEAM", List.of(colleague.email()), "zoom", true,
				"calendarId", UUID.randomUUID().toString());
		create(owner, bad).andExpect(status().is4xxClientError());
		assertThat(zoomSent).anyMatch(s -> s.method().equals("POST"));
		assertThat(zoomSent).anyMatch(s -> s.method().equals("DELETE") && s.path().equals("/meetings/85746065432"));
	}

	@Test
	void turningZoomOffDisconnectsEveryone() throws Exception {
		connectZoom(owner);
		JsonNode s = call(owner, put("/api/v1/calendar/settings"), Map.of("googleEnabled", true, "zoomEnabled", false), 200);
		assertThat(s.path("zoomEnabled").asBoolean()).isFalse();
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "ZOOM")).isEmpty();
		verify(zoom).revoke("zoom-refresh");
		mvc.perform(get("/api/v1/calendar/zoom/oauth/url").cookie(owner.cookie())).andExpect(status().isForbidden());
		assertThat(message(create(owner, meeting("TEAM", List.of(colleague.email()), "zoom", true)))).contains("turned off Zoom");
		assertThat(s.path("history")).anyMatch(h -> h.path("detail").asText().contains("Turned off Zoom"));
	}

	@Test
	void anExpiredZoomSignInAsksToReconnect() throws Exception {
		connectZoom(owner);
		CalConnection c = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "ZOOM").orElseThrow();
		c.setAccessExpiresAt(Instant.now().minusSeconds(10));
		connections.save(c);
		when(zoom.refresh("zoom-refresh")).thenThrow(new ZoomApiException(401, "Invalid Token!", "invalid_grant"));
		create(owner, meeting("TEAM", List.of(colleague.email()), "zoom", true)).andExpect(status().isConflict());
		JsonNode st = call(owner, get("/api/v1/calendar/zoom/status"), null, 200);
		assertThat(st.path("status").asText()).isEqualTo("NEEDS_RECONNECT");
		JsonNode bell = call(owner, get("/api/v1/calendar/google/alerts"), null, 200);
		assertThat(bell).anyMatch(a -> a.path("kind").asText().equals("RECONNECT") && a.path("title").asText().startsWith("Zoom"));
		// No Google meeting was made.
		assertThat(store).isEmpty();
	}

	// ── Zoom notices (deauthorization) ──────────────────────────────────

	static String hmac(String text) throws Exception {
		javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
		mac.init(new javax.crypto.spec.SecretKeySpec("zoom-webhook-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
		return java.util.HexFormat.of().formatHex(mac.doFinal(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
	}

	ResultActions notice(String body, long timestamp, boolean signed) throws Exception {
		String ts = String.valueOf(timestamp);
		var req = post("/api/v1/calendar/zoom/webhook").contentType(MediaType.APPLICATION_JSON).content(body)
				.header("x-zm-request-timestamp", ts);
		if (signed) {
			req.header("x-zm-signature", "v0=" + hmac("v0:" + ts + ":" + body));
		} else {
			req.header("x-zm-signature", "v0=" + hmac("v0:" + ts + ":{}"));
		}
		return mvc.perform(req);
	}

	static String deauthorized(String userId, String accountId) {
		return """
				{"event":"app_deauthorized","event_ts":1797230000000,"payload":{"account_id":"%s","user_id":"%s",
				 "signature":"x","deauthorization_time":"2026-12-14T08:00:00Z","client_id":"zoom-test-client"}}"""
				.formatted(accountId, userId);
	}

	@Test
	void zoomCanCheckTheEndpoint() throws Exception {
		long now = Instant.now().getEpochSecond();
		String body = "{\"event\":\"endpoint.url_validation\",\"payload\":{\"plainToken\":\"qgg8vlvZRS6UYooatFL8Aw\"},\"event_ts\":1}";
		JsonNode r = json.readTree(notice(body, now, true).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		assertThat(r.path("plainToken").asText()).isEqualTo("qgg8vlvZRS6UYooatFL8Aw");
		assertThat(r.path("encryptedToken").asText()).isEqualTo(hmac("qgg8vlvZRS6UYooatFL8Aw"));
		// A wrong signature, a missing one, or an old notice is refused.
		notice(body, now, false).andExpect(status().isUnauthorized());
		mvc.perform(post("/api/v1/calendar/zoom/webhook").contentType(MediaType.APPLICATION_JSON).content(body))
				.andExpect(status().isUnauthorized());
		notice(body, now - 600, true).andExpect(status().isUnauthorized());
	}

	@Test
	void removingTheAppInZoomDeletesTheTokens() throws Exception {
		connectZoom(owner);
		long now = Instant.now().getEpochSecond();
		// Old or forged notices change nothing.
		notice(deauthorized("zu-1", "acc-1"), now - 600, true).andExpect(status().isUnauthorized());
		notice(deauthorized("zu-1", "acc-1"), now, false).andExpect(status().isUnauthorized());
		// Another Zoom account with the same user id is not touched.
		notice(deauthorized("zu-1", "acc-other"), now, true).andExpect(status().isOk());
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "ZOOM")).isPresent();

		notice(deauthorized("zu-1", "acc-1"), now, true).andExpect(status().isOk());
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "ZOOM")).isEmpty();
		// Zoom already ended the grant: no revoke call.
		verify(zoom, never()).revoke(anyString());
		JsonNode st = call(owner, get("/api/v1/calendar/zoom/status"), null, 200);
		assertThat(st.path("connected").asBoolean()).isFalse();
		JsonNode s = call(owner, get("/api/v1/calendar/settings"), null, 200);
		assertThat(s.path("history")).anyMatch(h -> h.path("action").asText().equals("ZOOM_REMOVED_IN_ZOOM"));
		// Sent again (Zoom retries): still OK.
		notice(deauthorized("zu-1", "acc-1"), now, true).andExpect(status().isOk());
	}
}
