package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;

import com.crm.crm_backend.calendar.application.GoogleClient;
import com.crm.crm_backend.calendar.application.GoogleClient.GoogleApiException;
import com.crm.crm_backend.calendar.domain.CalConnection;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Phase 1 of Google Calendar: connect, status, calendars, disconnect, practice switch and clean-up when a
 * person leaves. Google itself is mocked ({@link GoogleClient}); everything else is the real app and database.
 */
class GoogleCalendarConnectionIntegrationTest extends GoogleCalendarTestBase {

	@Test
	void connectReadsAccountAndCalendarsAndNeverReturnsTokens() throws Exception {
		JsonNode before = getJson(owner, "/api/v1/calendar/google/status");
		assertThat(before.get("configured").asBoolean()).isTrue();
		assertThat(before.get("connected").asBoolean()).isFalse();
		assertThat(before.get("loginEmail").asText()).isEqualTo(owner.email());

		String page = connect(owner, "sub-1");
		assertThat(page).contains("Google Calendar is connected as dana@practice.example");

		String statusBody = mvc.perform(get("/api/v1/calendar/google/status").cookie(owner.cookie()))
				.andReturn().getResponse().getContentAsString();
		JsonNode s = json.readTree(statusBody);
		assertThat(s.get("connected").asBoolean()).isTrue();
		assertThat(s.get("workspaceAccount").asBoolean()).isTrue();
		assertThat(s.get("hostedDomain").asText()).isEqualTo("practice.example");
		assertThat(s.get("timeZone").asText()).isEqualTo("America/Chicago");
		assertThat(statusBody).doesNotContain("ya29").doesNotContain("refresh-");

		JsonNode cals = getJson(owner, "/api/v1/calendar/google/calendars");
		assertThat(cals).hasSize(3);
		assertThat(cals.get(0).get("primary").asBoolean()).isTrue();
		assertThat(cals.get(0).get("shown").asBoolean()).isTrue();
		// Shown by default = what the person already shows in Google.
		assertThat(cals.toString()).contains("\"name\":\"Holidays\"");
		for (JsonNode c : cals) {
			boolean expected = !c.get("name").asText().equals("Holidays");
			assertThat(c.get("shown").asBoolean()).as(c.get("name").asText()).isEqualTo(expected);
		}

		CalConnection row = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "GOOGLE").orElseThrow();
		assertThat(row.getAccessTokenEnc()).isNotBlank().doesNotContain("ya29");
		assertThat(cipher.decrypt(row.getRefreshTokenEnc())).isEqualTo("1//refresh-sub-1");
		assertThat(audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org)).anyMatch(a -> a.getAction().equals("GOOGLE_CONNECTED"));
	}

	@Test
	void missingCalendarPermissionIsRefused() throws Exception {
		when(google.exchangeCode("code-x")).thenReturn(tokenResponse("openid " + GoogleClient.SCOPE_CALENDAR_LIST, "a@b.example", null, "x"));
		when(google.authorizeUrl(anyString(), anyString())).thenReturn("https://accounts.google.com/x");
		mvc.perform(get("/api/v1/calendar/google/oauth/url").cookie(owner.cookie())).andExpect(status().isOk());
		ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
		verify(google).authorizeUrl(state.capture(), anyString());
		String page = mvc.perform(get("/api/v1/calendar/google/oauth/callback").param("code", "code-x").param("state", state.getValue()))
				.andReturn().getResponse().getContentAsString();
		assertThat(page).contains("leave every box ticked");
		verify(google).revoke("ya29.access-x");
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "GOOGLE")).isEmpty();
	}

	@Test
	void tamperedExpiredOrForeignStateIsRefused() throws Exception {
		String tampered = cipher.sign("gcal|" + org + "|" + owner.userId() + "|" + (Instant.now().getEpochSecond() + 600) + "|ab") + "x";
		assertThat(callback(tampered)).contains("not valid");

		String expired = cipher.sign("gcal|" + org + "|" + owner.userId() + "|" + (Instant.now().getEpochSecond() - 1) + "|ab");
		assertThat(callback(expired)).contains("took too long");

		// A valid signature for a person who isn't a member of that practice.
		UUID otherOrg = practice(1).getId();
		String foreign = cipher.sign("gcal|" + otherOrg + "|" + owner.userId() + "|" + (Instant.now().getEpochSecond() + 600) + "|ab");
		assertThat(callback(foreign)).contains("no longer a member");

		// A state signed for another purpose (RingCentral uses the same signer) is not accepted.
		String other = cipher.sign(org + "|" + owner.userId() + "|" + (Instant.now().getEpochSecond() + 600) + "|ab");
		assertThat(callback(other)).contains("not valid");

		verify(google, never()).exchangeCode(anyString());
	}

	private String callback(String state) throws Exception {
		return mvc.perform(get("/api/v1/calendar/google/oauth/callback").param("code", "c").param("state", state))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}

	@Test
	void peopleOnlyEverReachTheirOwnConnection() throws Exception {
		connect(owner, "sub-owner");
		String ownerCalendar = getJson(owner, "/api/v1/calendar/google/calendars").get(0).get("id").asText();

		Person member = person(org, "MEMBER");
		// Not connected: nothing to see, and someone else's calendar can't be touched.
		assertThat(getJson(member, "/api/v1/calendar/google/calendars")).isEmpty();
		mvc.perform(put("/api/v1/calendar/google/calendars/" + ownerCalendar).cookie(member.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"shown\":false}")).andExpect(status().isConflict());

		connect(member, "sub-member");
		mvc.perform(put("/api/v1/calendar/google/calendars/" + ownerCalendar).cookie(member.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"shown\":false}")).andExpect(status().isNotFound());
		assertThat(getJson(owner, "/api/v1/calendar/google/calendars").get(0).get("shown").asBoolean()).isTrue();

		// A person in another practice sees nothing of this one.
		Person stranger = person(practice(1).getId(), "OWNER");
		assertThat(getJson(stranger, "/api/v1/calendar/google/status").get("connected").asBoolean()).isFalse();
		mvc.perform(put("/api/v1/calendar/google/calendars/" + ownerCalendar).cookie(stranger.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"shown\":false}")).andExpect(status().isConflict());

		// Members can't open practice settings (who is connected).
		mvc.perform(get("/api/v1/calendar/settings").cookie(member.cookie())).andExpect(status().isForbidden());
		mvc.perform(put("/api/v1/calendar/settings").cookie(member.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"googleEnabled\":false}")).andExpect(status().isForbidden());
	}

	@Test
	void revokedGrantAsksToReconnect() throws Exception {
		connect(owner, "sub-r");
		CalConnection row = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "GOOGLE").orElseThrow();
		row.setAccessExpiresAt(Instant.now().minusSeconds(60));
		connections.saveAndFlush(row);
		when(google.refresh("1//refresh-sub-r")).thenThrow(new GoogleApiException(400, "Token has been expired or revoked.", "invalid_grant"));

		mvc.perform(post("/api/v1/calendar/google/calendars/refresh").cookie(owner.cookie())).andExpect(status().isConflict());

		JsonNode s = getJson(owner, "/api/v1/calendar/google/status");
		assertThat(s.get("status").asText()).isEqualTo("NEEDS_RECONNECT");
		assertThat(s.get("connected").asBoolean()).isFalse();
		CalConnection after = connections.findById(row.getId()).orElseThrow();
		assertThat(after.getRefreshTokenEnc()).isNull();
		assertThat(audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org)).anyMatch(a -> a.getAction().equals("GOOGLE_NEEDS_RECONNECT"));

		// Reconnecting brings it back.
		connect(owner, "sub-r");
		assertThat(getJson(owner, "/api/v1/calendar/google/status").get("status").asText()).isEqualTo("CONNECTED");
	}

	@Test
	void refreshedTokenIsKeptWhenTheCalendarListIsReadAgain() throws Exception {
		connect(owner, "sub-t");
		CalConnection row = connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "GOOGLE").orElseThrow();
		row.setAccessExpiresAt(Instant.now().minusSeconds(60));
		connections.saveAndFlush(row);
		when(google.refresh("1//refresh-sub-t")).thenReturn(json.readTree("{\"access_token\":\"ya29.new\",\"expires_in\":3599}"));
		when(google.calendarGet(eq("ya29.new"), anyString())).thenReturn(calendarList());

		mvc.perform(post("/api/v1/calendar/google/calendars/refresh").cookie(owner.cookie())).andExpect(status().isOk());

		CalConnection after = connections.findById(row.getId()).orElseThrow();
		assertThat(cipher.decrypt(after.getAccessTokenEnc())).isEqualTo("ya29.new");
		// Google sends no new refresh token on refresh: the old one stays.
		assertThat(cipher.decrypt(after.getRefreshTokenEnc())).isEqualTo("1//refresh-sub-t");
	}

	@Test
	void disconnectEndsTheGrantAtGoogle() throws Exception {
		connect(owner, "sub-d");
		mvc.perform(post("/api/v1/calendar/google/disconnect").cookie(owner.cookie())).andExpect(status().isNoContent());
		verify(google).revoke("1//refresh-sub-d");
		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, owner.userId(), "GOOGLE")).isEmpty();
		assertThat(getJson(owner, "/api/v1/calendar/google/calendars")).isEmpty();
	}

	@Test
	void turningGoogleOffDisconnectsEveryoneAndBlocksNewConnections() throws Exception {
		Person member = person(org, "MEMBER");
		connect(owner, "sub-o");
		connect(member, "sub-m");
		assertThat(getJson(owner, "/api/v1/calendar/settings").get("people")).hasSize(2);

		mvc.perform(put("/api/v1/calendar/settings").cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"googleEnabled\":false}")).andExpect(status().isOk());

		assertThat(connections.findByOrganizationIdAndProvider(org, "GOOGLE")).isEmpty();
		verify(google).revoke("1//refresh-sub-o");
		verify(google).revoke("1//refresh-sub-m");
		assertThat(getJson(member, "/api/v1/calendar/google/status").get("allowed").asBoolean()).isFalse();
		mvc.perform(get("/api/v1/calendar/google/oauth/url").cookie(member.cookie())).andExpect(status().isForbidden());

		mvc.perform(put("/api/v1/calendar/settings").cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"googleEnabled\":true}")).andExpect(status().isOk());
		assertThat(getJson(member, "/api/v1/calendar/google/status").get("allowed").asBoolean()).isTrue();
	}

	@Test
	void settingsWorkWhenNobodyIsConnected() throws Exception {
		mvc.perform(put("/api/v1/calendar/settings").cookie(owner.cookie())
				.contentType(MediaType.APPLICATION_JSON).content("{\"googleEnabled\":false}")).andExpect(status().isOk());
		JsonNode s = getJson(owner, "/api/v1/calendar/settings");
		assertThat(s.get("googleEnabled").asBoolean()).isFalse();
		assertThat(s.get("people")).isEmpty();
		assertThat(s.get("history").get(0).get("detail").asText()).isEqualTo("Turned off Google Calendar connections");
	}

	@Test
	void removingSomeoneFromThePracticeRemovesTheirGoogleConnection() throws Exception {
		Person member = person(org, "MEMBER");
		connect(member, "sub-leaver");
		mvc.perform(delete("/api/v1/team/members/" + member.userId()).cookie(owner.cookie())).andExpect(status().is2xxSuccessful());

		assertThat(connections.findByOrganizationIdAndUserIdAndProvider(org, member.userId(), "GOOGLE")).isEmpty();
		verify(google).revoke("1//refresh-sub-leaver");
		assertThat(audit.findTop50ByOrganizationIdOrderByCreatedAtDesc(org)).anyMatch(a -> a.getAction().equals("GOOGLE_REMOVED_WITH_MEMBER"));
	}

	@Test
	void consentUrlSuggestsTheLoginEmailAndAsksForCalendarScopes() {
		var config = new com.crm.crm_backend.calendar.application.GoogleConfig("true", "cid", "secret", "", "", "", "8080", "http://localhost:5173");
		String url = new GoogleClient(config).authorizeUrl("st", "dana@practice.example");
		assertThat(url).startsWith("https://accounts.google.com/o/oauth2/v2/auth?")
				.contains("login_hint=dana%40practice.example")
				.contains("access_type=offline")
				.contains("prompt=consent")
				.contains(GoogleClient.enc(GoogleClient.SCOPE_EVENTS))
				.contains("redirect_uri=" + GoogleClient.enc("http://localhost:8080/api/v1/calendar/google/oauth/callback"));
		assertThat(List.of(url.split("&"))).noneMatch(p -> p.startsWith("client_secret"));
	}
}
