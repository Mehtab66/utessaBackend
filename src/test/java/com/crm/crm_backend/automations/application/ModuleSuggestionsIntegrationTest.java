package com.crm.crm_backend.automations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.crm.crm_backend.automations.application.ModuleSuggestions.Setup;
import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;

import jakarta.mail.Address;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;

/** The cases of the plan for job L, module suggestions. */
@AutoConfigureMockMvc
class ModuleSuggestionsIntegrationTest extends BillingIntegrationTestBase {

	private static final ZoneId ZONE = ZoneId.of("America/New_York");
	/** A Wednesday far from holidays: the test walks on in steps of 14 days. */
	private static final LocalDate WED = LocalDate.of(2027, 1, 6);

	@MockitoBean
	JavaMailSender mail;
	@Autowired
	ModuleSuggestions suggestions;
	@Autowired
	EntitlementService entitlements;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	MockMvc mvc;

	UUID org;
	Cookie owner;
	String email;
	UUID subscription;

	@BeforeEach
	void setUp() {
		when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
		lenient().when(catalog.sellsModule(any())).thenReturn(true);
		jdbc.update("DELETE FROM module_suggestion_texts");
		suggestions.save(new Setup("Utessa Test, 1 Test Street, Dover, DE 19901", false), "Test");
		org = practice(100).getId();
		owner = memberSession(org, "OWNER");
		email = ownerEmail(org);
	}

	@AfterEach
	void tearDown() {
		jdbc.update("DELETE FROM module_suggestion_texts");
		jdbc.update("DELETE FROM module_suggestion_settings");
	}

	private String ownerEmail(UUID practice) {
		return jdbc.queryForObject("SELECT u.email FROM memberships m JOIN users u ON u.id = m.user_id WHERE m.organization_id = ? AND m.role::text = 'OWNER' ORDER BY m.created_at LIMIT 1", String.class, practice);
	}

	private static Instant at(LocalDate day, int hour) {
		return day.atTime(hour, 5).atZone(ZONE).toInstant();
	}

	/** Paying since {@code since} for these modules, bought in this order. */
	private UUID pays(UUID practice, LocalDate since, String... modules) {
		UUID sub = billingRow(practice, "cus_" + practice, "sub_" + practice).getId();
		jdbc.update("UPDATE organization_subscriptions SET subscription_status = 'active', billing_interval = 'MONTHLY', paid_billing_started_at = ?, current_period_end = ? WHERE id = ?",
				Timestamp.from(at(since, 9)), Timestamp.from(at(since.plusYears(3), 9)), sub);
		int i = 0;
		for (String m : modules) {
			buy(sub, m, at(since, 9).minusSeconds(60 - i++));
		}
		entitlements.evict(practice);
		return sub;
	}

	private void buy(UUID sub, String module, Instant when) {
		jdbc.update("""
				INSERT INTO subscription_items (id, subscription_id, module_key, stripe_subscription_item_id, stripe_price_id, quantity, billing_interval, unit_amount, currency, created_at, updated_at)
				VALUES (?, ?, ?, ?, 'price_x', 1, 'MONTHLY', 3000, 'usd', ?, ?)
				""", UUID.randomUUID(), sub, module, "si_" + UUID.randomUUID(), Timestamp.from(when), Timestamp.from(when));
	}

	private void run(LocalDate day, int hour) {
		suggestions.run(List.of(org), at(day, hour));
	}

	private List<String> kinds() {
		return jdbc.queryForList("SELECT kind FROM module_suggestions WHERE organization_id = ? AND status = 'SENT' ORDER BY created_at", String.class, org);
	}

	private MimeMessage lastEmail() {
		ArgumentCaptor<MimeMessage> c = ArgumentCaptor.forClass(MimeMessage.class);
		Mockito.verify(mail, Mockito.atLeastOnce()).send(c.capture());
		return c.getValue();
	}

	private static String text(MimeMessage m) throws Exception {
		return part(m).replace("\r\n", "\n");
	}

	/** The plain text part. */
	private static String part(jakarta.mail.Part p) throws Exception {
		if (p.getContent() instanceof jakarta.mail.Multipart mp) {
			for (int i = 0; i < mp.getCount(); i++) {
				String t = part(mp.getBodyPart(i));
				if (t != null) {
					return t;
				}
			}
			return null;
		}
		return p.getContent().toString();
	}

	@Test
	void oneModuleOneEmailAtATimeThenOneOverviewThenEvery90Days() throws Exception {
		pays(org, WED, "crm");
		for (int d = 0; d < 13; d++) {
			run(WED.plusDays(d), 11);
		}
		assertThat(kinds()).as("the first 14 days are quiet").isEmpty();
		run(WED.plusDays(14), 9);
		assertThat(kinds()).as("before 10:00").isEmpty();
		run(WED.plusDays(14), 10);
		run(WED.plusDays(14), 11);
		assertThat(kinds()).containsExactly("ops");
		MimeMessage first = lastEmail();
		String name = organizations.findById(org).orElseThrow().getName();
		assertThat(first.getSubject()).isEqualTo("Keep licenses and vendor BAAs in one place");
		assertThat(text(first)).startsWith("Hi OWNER,\n\nYou already track patients and referrals in Utessa. Operations does the same for your providers, staff and vendors.\n\nWith Operations you can:\n• See which")
				.contains("\n\nPrice for " + name + ": $40 a month. You can remove it at any time.\n\n— Utessa").contains("See Operations: http").contains("/app/modules?plans=ops&suggestion=")
				.contains("Unsubscribe from suggestions: http").contains("1 Test Street").doesNotContain("{");
		assertThat(first.getHeader("List-Unsubscribe-Post")).containsExactly("List-Unsubscribe=One-Click");
		assertThat(first.getHeader("List-Unsubscribe")[0]).contains("/api/v1/public/suggestions/");

		for (int d = 15; d <= 84; d++) {
			run(WED.plusDays(d), 10);
		}
		assertThat(kinds()).containsExactly("ops", "mkt", "tc", "pm", "overview");
		assertThat(text(lastEmail())).contains("You use Patient Access today. These work with it:\n\n• Operations: licenses, staff, vendors and documents\n• Marketing:");
		for (int d = 85; d <= 265; d++) {
			run(WED.plusDays(d), 10);
		}
		assertThat(kinds()).as("then one every 90 days, from the best fit").containsExactly("ops", "mkt", "tc", "pm", "overview", "ops", "mkt");
		List<Timestamp> times = jdbc.queryForList("SELECT created_at FROM module_suggestions WHERE organization_id = ? ORDER BY created_at", Timestamp.class, org);
		for (int i = 1; i < times.size(); i++) {
			assertThat(java.time.Duration.between(times.get(i - 1).toInstant(), times.get(i).toInstant()).toHours()).isGreaterThanOrEqualTo(i < 5 ? 14 * 24 - 8 : 90 * 24 - 8);
		}
	}

	@Test
	void severalModulesUseTheFirstBoughtAndAllModulesHearNothing() throws Exception {
		subscription = pays(org, WED, "tc", "crm");
		run(WED.plusDays(14), 10);
		assertThat(kinds()).containsExactly("ops");
		assertThat(text(lastEmail())).contains("You already track hours. Operations adds staff records, licenses and documents.");
		buy(subscription, "ops", at(WED.plusDays(20), 9));
		entitlements.evict(org);
		run(WED.plusDays(28), 10);
		assertThat(kinds()).as("bought one: 14 quiet days").hasSize(1);
		run(WED.plusDays(34), 10);
		assertThat(kinds()).containsExactly("ops", "pm");
		run(WED.plusDays(48), 10);
		assertThat(kinds()).as("Marketing is the only one left to tell about").containsExactly("ops", "pm", "mkt");
		buy(subscription, "pm", at(WED.plusDays(49), 9));
		buy(subscription, "mkt", at(WED.plusDays(49), 9));
		entitlements.evict(org);
		for (int d = 50; d < 200; d++) {
			run(WED.plusDays(d), 10);
		}
		assertThat(kinds()).as("all five: never again").hasSize(3);
	}

	@Test
	void oneMissingModuleGetsNoOverviewAndALookMovesAModuleUp() {
		pays(org, WED, "crm", "ops", "mkt");
		suggestions.looked(org, BillingModule.PROJECTS);
		run(WED.plusDays(14), 10);
		assertThat(kinds()).as("looked at Projects").containsExactly("pm");

		org = practice(100).getId();
		memberSession(org, "OWNER");
		pays(org, WED, "crm", "ops", "mkt", "tc");
		for (int d = 14; d < 90; d++) {
			run(WED.plusDays(d), 10);
		}
		assertThat(kinds()).containsExactly("pm");
	}

	@Test
	void onlyAllowedDaysAndNeverOnAHoliday() {
		assertThat(ModuleSuggestions.allowedTime(time(LocalDate.of(2027, 1, 4), 11))).as("Monday").isFalse();
		assertThat(ModuleSuggestions.allowedTime(time(LocalDate.of(2027, 1, 5), 11))).isTrue();
		assertThat(ModuleSuggestions.allowedTime(time(LocalDate.of(2027, 1, 8), 11))).as("Friday").isFalse();
		assertThat(ModuleSuggestions.allowedTime(time(LocalDate.of(2027, 11, 25), 11))).as("Thanksgiving").isFalse();
		assertThat(ModuleSuggestions.allowedTime(time(LocalDate.of(2027, 11, 11), 11))).as("Veterans Day").isFalse();
		assertThat(ModuleSuggestions.allowedTime(time(LocalDate.of(2027, 11, 18), 11))).isTrue();
		assertThat(ModuleSuggestions.allowedTime(time(LocalDate.of(2027, 1, 5), 17))).as("evening").isFalse();
	}

	private static ZonedDateTime time(LocalDate day, int hour) {
		return day.atTime(hour, 0).atZone(ZONE);
	}

	@Test
	void noAddressPausedTrialUnpaidOrEndingSendsNothing() {
		subscription = pays(org, WED, "crm");
		LocalDate day = WED.plusDays(14);
		suggestions.save(new Setup(null, false), "Test");
		run(day, 10);
		suggestions.save(new Setup("1 Test Street, Dover, DE", true), "Test");
		run(day, 10);
		assertThat(kinds()).as("no address, or paused").isEmpty();
		suggestions.save(new Setup("1 Test Street, Dover, DE", false), "Test");
		for (String change : List.of("subscription_status = 'past_due'", "subscription_status = 'active', cancel_at_period_end = TRUE", "cancel_at_period_end = FALSE, subscription_status = 'canceled'")) {
			jdbc.update("UPDATE organization_subscriptions SET " + change + " WHERE id = ?", subscription);
			entitlements.evict(org);
			run(day, 10);
			assertThat(kinds()).as(change).isEmpty();
		}
		UUID paying = org;
		org = practice(1).getId();
		memberSession(org, "OWNER");
		run(day, 10);
		assertThat(kinds()).as("free trial").isEmpty();

		org = paying;
		jdbc.update("UPDATE organization_subscriptions SET subscription_status = 'active' WHERE id = ?", subscription);
		entitlements.evict(org);
		suggestions.save("ops", suggestions.text("ops"), true, "Test");
		run(day, 10);
		assertThat(kinds()).as("Operations is paused: the next one").containsExactly("mkt");
	}

	@Test
	void notForSaleAndRemovedModulesAreNotSuggestedAndThePriceCanBeMissing() throws Exception {
		subscription = pays(org, WED, "crm");
		when(catalog.sellsModule(BillingModule.OPERATIONS)).thenReturn(false);
		buy(subscription, "mkt", at(WED, 9));
		jdbc.update("UPDATE subscription_items SET status = 'REMOVED', updated_at = ? WHERE subscription_id = ? AND module_key = 'mkt'", Timestamp.from(at(WED.plusDays(5), 9)), subscription);
		entitlements.evict(org);
		Mockito.doThrow(new IllegalStateException("down")).when(catalog).modulePrice(eq(BillingModule.TIME_CLOCK), any());
		run(WED.plusDays(14), 10);
		assertThat(kinds()).containsExactly("tc");
		assertThat(text(lastEmail())).doesNotContain("Price for").doesNotContain("{").contains("payroll file for your provider\n\n— Utessa");
		run(WED.plusDays(28), 10);
		run(WED.plusDays(42), 10);
		assertThat(kinds()).as("Marketing was removed less than 90 days ago").containsExactly("tc", "pm", "overview");
		run(WED.plusDays(98), 10);
		assertThat(kinds()).endsWith("mkt");
	}

	@Test
	void onePersonWithTwoPracticesGetsOneInFourteenDays() {
		pays(org, WED, "crm");
		UUID first = org;
		UUID second = practice(100).getId();
		jdbc.update("INSERT INTO memberships (id, user_id, organization_id, role) SELECT ?, user_id, ?, role FROM memberships WHERE organization_id = ?", UUID.randomUUID(), second, first);
		// A second owner of the first practice hears nothing
		memberSession(first, "OWNER");
		pays(second, WED, "crm");
		suggestions.run(List.of(first, second), at(WED.plusDays(14), 10));
		assertThat(jdbc.queryForList("SELECT organization_id FROM module_suggestions WHERE email = ?", UUID.class, email)).containsExactly(first);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM module_suggestions WHERE organization_id IN (?, ?)", Integer.class, first, second)).isEqualTo(1);
		suggestions.run(List.of(second, first), at(WED.plusDays(28), 10));
		assertThat(jdbc.queryForList("SELECT organization_id FROM module_suggestions WHERE email = ? ORDER BY created_at", UUID.class, email)).containsExactly(first, second);
	}

	@Test
	void failedEmailsTryThreeTimesAndABuyInBetweenStopsThem() {
		subscription = pays(org, WED, "crm");
		doThrow(new MailSendException("down")).when(mail).send(any(MimeMessage.class));
		Instant t = at(WED.plusDays(14), 10);
		suggestions.run(List.of(org), t);
		suggestions.run(List.of(org), t.plusSeconds(600));
		assertThat(jdbc.queryForObject("SELECT attempts FROM module_suggestions WHERE organization_id = ?", Integer.class, org)).isEqualTo(1);
		buy(subscription, "ops", t.plusSeconds(700));
		entitlements.evict(org);
		doNothing().when(mail).send(any(MimeMessage.class));
		suggestions.run(List.of(org), t.plusSeconds(1500));
		assertThat(jdbc.queryForObject("SELECT status FROM module_suggestions WHERE organization_id = ?", String.class, org)).isEqualTo("DROPPED");

		org = practice(100).getId();
		memberSession(org, "OWNER");
		pays(org, WED, "crm");
		doThrow(new MailSendException("down")).when(mail).send(any(MimeMessage.class));
		for (int i = 0; i < 12; i++) {
			suggestions.run(List.of(org), t.plusSeconds(1300L * i));
		}
		Map<String, Object> row = jdbc.queryForMap("SELECT status, attempts FROM module_suggestions WHERE organization_id = ?", org);
		assertThat(row.get("status")).isEqualTo("FAILED");
		assertThat(row.get("attempts")).isEqualTo(3);
	}

	@Test
	void anAddressThatDoesNotExistIsNotTriedAgain() throws Exception {
		pays(org, WED, "crm");
		SendFailedException refused = new SendFailedException("Invalid Addresses", null, new Address[0], new Address[0], new Address[] { new InternetAddress(email) });
		doThrow(new MailSendException(Map.of("message", refused))).when(mail).send(any(MimeMessage.class));
		run(WED.plusDays(14), 10);
		assertThat(jdbc.queryForObject("SELECT reason FROM module_suggestion_stops WHERE email = ?", String.class, email)).isEqualTo("RETURNED");
		doNothing().when(mail).send(any(MimeMessage.class));
		run(WED.plusDays(28), 10);
		assertThat(kinds()).isEmpty();
	}

	@Test
	void freeAccountsGetOneTrialEmail() throws Exception {
		jdbc.update("UPDATE organizations SET referrals_free = TRUE, trial_starts_at = created_at, trial_ends_at = created_at, created_at = ? WHERE id = ?", Timestamp.from(at(WED, 9)), org);
		entitlements.evict(org);
		run(WED.plusDays(13), 10);
		assertThat(kinds()).isEmpty();
		run(WED.plusDays(14), 10);
		run(WED.plusDays(28), 10);
		run(WED.plusDays(140), 10);
		assertThat(kinds()).containsExactly("trial");
		assertThat(lastEmail().getSubject()).isEqualTo("Try Utessa free for 14 days");
		assertThat(text(lastEmail())).contains("You don't need a card to start.").contains("Start free trial: http").contains("/app/crm/appointments?suggestion=");
	}

	@Test
	void unsubscribeWorksWithoutSigningInAndOnlyByAButton() throws Exception {
		pays(org, WED, "crm");
		run(WED.plusDays(14), 10);
		String token = jdbc.queryForObject("SELECT token FROM module_suggestions WHERE organization_id = ?", String.class, org);
		String url = "/api/v1/public/suggestions/" + token;
		mvc.perform(get(url)).andExpect(status().isOk()).andExpect(jsonPath("$.email").value(email)).andExpect(jsonPath("$.on").value(true));
		mvc.perform(get(url)).andExpect(jsonPath("$.on").value(true));
		mvc.perform(get(url).cookie(new Cookie(owner.getName(), "old-sign-in"))).andExpect(status().isOk());
		mvc.perform(post(url + "/unsubscribe").contentType(MediaType.APPLICATION_FORM_URLENCODED).content("List-Unsubscribe=One-Click")).andExpect(status().isNoContent());
		mvc.perform(get(url)).andExpect(jsonPath("$.on").value(false));
		run(WED.plusDays(28), 10);
		assertThat(kinds()).hasSize(1);
		mvc.perform(get("/api/v1/suggestions/mine").cookie(owner)).andExpect(jsonPath("$.on").value(false));
		mvc.perform(put("/api/v1/suggestions/mine").cookie(owner).contentType(MediaType.APPLICATION_JSON).content("{\"on\":true}")).andExpect(jsonPath("$.on").value(true));
		run(WED.plusDays(28), 10);
		assertThat(kinds()).hasSize(2);
		mvc.perform(get("/api/v1/public/suggestions/nope")).andExpect(status().isNotFound());
		mvc.perform(get("/api/v1/suggestions/mine").cookie(memberSession(org, "MANAGER"))).andExpect(status().isForbidden());
	}

	@Test
	void clicksAndPurchasesAreCountedAndOnlyPlatformAdminsSeeThem() throws Exception {
		subscription = pays(org, WED, "crm");
		run(WED.plusDays(14), 10);
		String token = jdbc.queryForObject("SELECT token FROM module_suggestions WHERE organization_id = ?", String.class, org);
		int[] before = suggestions.results().get("ops");
		mvc.perform(post("/api/v1/suggestions/clicked").param("token", token).cookie(owner)).andExpect(status().isNoContent());
		buy(subscription, "ops", at(WED.plusDays(20), 9));
		int[] after = suggestions.results().get("ops");
		assertThat(after[0]).isEqualTo(before[0]);
		assertThat(after[1]).isEqualTo(before[1] + 1);
		assertThat(after[2]).isEqualTo(before[2] + 1);
		mvc.perform(get("/api/v1/platform/suggestions").cookie(owner)).andExpect(status().isForbidden());
		mvc.perform(put("/api/v1/platform/suggestions").cookie(owner).contentType(MediaType.APPLICATION_JSON).content("{\"paused\":true}")).andExpect(status().isForbidden());
	}

	@Test
	void changedWordingIsCheckedAndUsed() throws Exception {
		var standard = suggestions.text("ops");
		assertThat(catchThrowable(() -> suggestions.save("ops", new SuggestionTexts.Text("Hi", "{patient}", standard.firstLines()), false, "T")))
				.hasMessageContaining("{patient}");
		suggestions.save("ops", new SuggestionTexts.Text("New subject", standard.body(), standard.firstLines()), false, "T");
		pays(org, WED, "crm");
		run(WED.plusDays(14), 10);
		assertThat(lastEmail().getSubject()).isEqualTo("New subject");
		suggestions.save("ops", standard, false, "T");
		assertThat(jdbc.queryForObject("SELECT subject FROM module_suggestion_texts WHERE kind = 'ops'", String.class)).isNull();
	}
}
