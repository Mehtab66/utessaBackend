package com.crm.crm_backend.crm.application;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.net.AuthenticatedConnectProxy;
import com.crm.crm_backend.shared.net.SystemTrust;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Availity's Coverages API on Availity Extend (build.api.availity.com). A check is sent as JSON, then Availity asks the insurer, and we look
 * again until the answer is there. We send the basics; when Availity says an insurer needs more, only that is added. Patient details are
 * never written to the log.
 */
@Component
public class AvailityClient implements EligibilityClient {

	private static final Logger log = LoggerFactory.getLogger(AvailityClient.class);
	private static final int MAX_LINES = 12;
	/** X12 service types of an office visit: what a patient pays a copay for. */
	private static final Set<String> OFFICE = Set.of("98", "BY", "BZ", "A0", "A3");
	private static final Duration LIST_AGE = Duration.ofHours(24);

	private final String tokenUrl;
	private final long pollMs;
	private final Duration patience;
	private final ObjectMapper json = new ObjectMapper();
	private final HttpClient http;

	/** One sign-in per account: a practice's checks never use another one's. */
	private final Map<Keys, Session> sessions = new ConcurrentHashMap<>();
	/** The insurers of each account: which ones it may ask depends on its contract. */
	private final Map<Keys, InsurerList> lists = new ConcurrentHashMap<>();
	/** What an insurer asked for besides the basics, by payer ID, so its next check has it from the start. */
	private final Map<String, Set<String>> extras = new ConcurrentHashMap<>();

	private record Keys(String clientId, String clientSecret, String scope) {
	}

	private static class Session {
		private String token;
		private Instant until = Instant.EPOCH;
	}

	private static class InsurerList {
		private volatile List<Payer> insurers = List.of();
		private volatile Instant at = Instant.EPOCH;
	}

	public AvailityClient(String tokenUrl, long pollMs, long patienceSeconds) {
		this(tokenUrl, pollMs, patienceSeconds, "");
	}

	@Autowired
	public AvailityClient(@Value("${availity.token-url:https://avlogin.availity.com/oauth/v1/token}") String tokenUrl, @Value("${availity.poll-ms:8000}") long pollMs,
			@Value("${availity.patience-seconds:120}") long patienceSeconds, @Value("${availity.https-proxy:}") String httpsProxy) {
		this.tokenUrl = tokenUrl.trim();
		this.pollMs = pollMs;
		this.patience = Duration.ofSeconds(patienceSeconds);
		this.http = buildHttp(httpsProxy);
	}

	/** Direct when the proxy URL is empty. Otherwise HTTPS CONNECT through that HTTP proxy, with the same timeouts. */
	private static HttpClient buildHttp(String httpsProxy) {
		HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).sslContext(SystemTrust.sslContext());
		String raw = httpsProxy == null ? "" : httpsProxy.trim();
		if (raw.isEmpty()) {
			return builder.build();
		}
		URI proxy;
		try {
			proxy = URI.create(raw);
		} catch (IllegalArgumentException ex) {
			throw new IllegalStateException("AVAILITY_HTTPS_PROXY is not a valid URL.");
		}
		if (proxy.getHost() == null || proxy.getHost().isBlank()) {
			throw new IllegalStateException("AVAILITY_HTTPS_PROXY needs a host and port.");
		}
		int port = proxy.getPort() > 0 ? proxy.getPort() : 80;
		String userInfo = proxy.getUserInfo();
		if (userInfo != null && !userInfo.isBlank()) {
			int split = userInfo.indexOf(':');
			String user = URLDecoder.decode(split < 0 ? userInfo : userInfo.substring(0, split), StandardCharsets.UTF_8);
			String pass = split < 0 ? "" : URLDecoder.decode(userInfo.substring(split + 1), StandardCharsets.UTF_8);
			// HttpClient drops Authorization when an Authenticator is set, so CONNECT auth is done by a localhost relay.
			try {
				AuthenticatedConnectProxy local = AuthenticatedConnectProxy.start(proxy.getHost(), port, user, pass);
				builder.proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", local.port())));
			} catch (IOException ex) {
				throw new IllegalStateException("Could not start the local Availity proxy relay.");
			}
		} else {
			builder.proxy(ProxySelector.of(new InetSocketAddress(proxy.getHost(), port)));
		}
		log.info("Availity outbound HTTPS is using the configured proxy.");
		return builder.build();
	}

	/** Availity refused the sign-in, or the account may not use this API. blocked: its firewall stopped our server, so the keys are not the reason. */
	private static class RefusedException extends RuntimeException {
		private final boolean blocked;

		RefusedException(boolean blocked) {
			this.blocked = blocked;
		}
	}

	@Override
	public SignIn signIn(Account a) {
		sessions.remove(keys(a)); // ask Availity now, not our memory
		try {
			token(a);
			return SignIn.OK;
		} catch (RefusedException ex) {
			return ex.blocked ? SignIn.BLOCKED : SignIn.REFUSED;
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return SignIn.NO_ANSWER;
		} catch (IOException ex) {
			return SignIn.NO_ANSWER;
		}
	}

	// ── the check ───────────────────────────────────────────────────────

	@Override
	public Answer check(Account a, Question q) {
		if (!a.on()) {
			return Answer.problem("OFF", "Insurance checks are turned off.", false);
		}
		try {
			return a.live() ? real(a, q) : ask(a, demo(q.payerId()), q); // test mode: never anything about the patient
		} catch (RefusedException ex) {
			log.error("The eligibility check did not go through to Availity; the reason is in the error just before this one.");
			return Answer.problem("KEY", a.own() && !ex.blocked
					? "Availity did not accept your practice's keys. An owner or admin can check them on the Integrations page."
					: "Utessa's connection to Availity does not work. Please contact Utessa support.", false);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return Answer.problem("NETWORK", "The check was stopped.", true);
		} catch (IOException ex) {
			log.warn("Eligibility check failed: {}", ex.getClass().getSimpleName());
			return Answer.problem("NETWORK", "Availity did not answer.", true);
		}
	}

	/** Availity's sandbox clinic and the parts every sandbox check shares. Made up; never anything about the patient. */
	private static final Map<String, String> DEMO = Map.ofEntries(Map.entry("providerNpi", "2154879631"), Map.entry("providerTaxIdentifier", "345678966"),
			Map.entry("asOfDate", "2026-07-21"), Map.entry("subscriberRelationshipCode", "18"), Map.entry("serviceTypes", "30"), Map.entry("patientState", "FL"),
			Map.entry("providerLastName", "Smith"), Map.entry("providerType", "Professional"), Map.entry("placeOfServiceCode", "11"),
			Map.entry("submitterIdentifier", "987654321"));

	/** Sandbox member: payer, member ID, first, last, born, sex. */
	private record SandboxMember(String payer, String member, String first, String last, String born, String sex) {
	}

	/** One made-up member per sandbox insurer, each giving a different answer (from Availity's sandbox collection). */
	private static final Map<String, SandboxMember> SANDBOX_MEMBERS = Map.of(
			"EGCH01", new SandboxMember("EGCH01", "MBR1001", "Michael", "Smith", "1985-03-12", "Male"), // active
			"BPHP01", new SandboxMember("BPHP01", "MBR1002", "Sarah", "Johnson", "1990-07-22", "Female"), // coverage ended
			"SCB001", new SandboxMember("SCB001", "MBR1006", "Maria", "Gomez", "1995-09-30", "Female"), // active, with office visit 99213
			"NSBP01", new SandboxMember("NSBP01", "NOTFOUND-1001", "Unknown", "Unknown", "1990-01-15", "Male")); // member not found

	/** The sandbox member for the chosen insurer; Evergreen's active member for any other. */
	private static Map<String, String> demo(String payerId) {
		SandboxMember m = SANDBOX_MEMBERS.getOrDefault(payerId == null ? "" : payerId.toUpperCase(Locale.ROOT), SANDBOX_MEMBERS.get("EGCH01"));
		Map<String, String> f = new LinkedHashMap<>();
		f.put("payerIdentifier", m.payer());
		f.put("memberIdentifier", m.member());
		f.put("patientFirstName", m.first());
		f.put("patientLastName", m.last());
		f.put("patientBirthDate", m.born());
		f.put("patientGender", m.sex());
		f.putAll(DEMO);
		if ("SCB001".equals(m.payer())) {
			f.put("procedureCodes", "99213");
		}
		return f;
	}

	private static final String COVERAGES = "/api/v1/coverages";

	private static final List<Payer> SANDBOX_INSURERS = List.of(new Payer("EGCH01", "Evergreen Choice Health (sandbox, active)"),
			new Payer("BPHP01", "BluePeak Health Plan (sandbox, ended)"), new Payer("SCB001", "SummitCare Benefits (sandbox, active)"),
			new Payer("NSBP01", "Northstar Benefit Plan (sandbox, not found)"));

	private Answer ask(Account a, Map<String, String> form, Question q) throws IOException, InterruptedException {
		HttpResponse<String> res = send(a, "POST", COVERAGES, body(form));
		Instant until = Instant.now().plus(patience);
		String lastId = "";
		for (int round = 0;; round++) {
			if (!a.live()) {
				// Test mode only: Availity's sandbox answers carry made-up members, never a patient. Never logged in live mode.
				log.info("Availity sandbox reply {}: HTTP {} location={} body={}", round, res.statusCode(), res.headers().firstValue("Location").orElse("-"),
						res.body() == null ? "" : CrmSupport.truncate(res.body().replaceAll("\\s+", " "), 3000));
			}
			JsonNode n = read(res.body());
			if (res.statusCode() == 429 || res.statusCode() >= 500) {
				return Answer.problem(String.valueOf(res.statusCode()), "Availity is busy.", true);
			}
			if (!a.live() && res.statusCode() == 400 && !lastId.isEmpty() && n != null && "path.identifier".equals(text(n.path("errors").path(0), "field"))
					&& Instant.now().isBefore(until)) {
				// Availity's sandbox sometimes does not know its own answer yet: look again a little later
				Thread.sleep(waitBefore(round, until));
				log.info("Availity sandbox: looking again with id {}", lastId);
				res = send(a, "GET", COVERAGES + "/" + URLEncoder.encode(lastId, StandardCharsets.UTF_8), null);
				continue;
			}
			if (n == null || res.statusCode() >= 300) {
				log.warn("Eligibility check refused: HTTP {}", res.statusCode());
				if (a.live() && n != null && res.statusCode() == 400) {
					Set<String> missing = missing(n.path("errors"));
					if (!missing.isEmpty()) {
						throw new MissingException(missing);
					}
				}
				JsonNode first = n == null ? null : n.path("errors").path(0);
				return first == null || first.isMissingNode()
						? Answer.problem(String.valueOf(res.statusCode()), "Availity did not accept this check. Choose the insurance company from the list again.", false)
						: refused(first);
			}
			JsonNode c = n.path("coverages").isArray() ? n.path("coverages").path(0) : n;
			String id = text(c, "id").isEmpty() ? text(c, "identifier") : text(c, "id");
			String code = text(c, "statusCode");
			if (!"0".equals(code) && !"R1".equals(code)) {
				// Not deleted at Availity: a DELETE is one more billed request, and Availity removes answers by itself after a day
				return answer(c, code, q);
			}
			if (id.isEmpty() || Instant.now().isAfter(until)) {
				return Answer.problem("SLOW", "The insurer has not answered yet.", true); // sending it again picks up the same request
			}
			Thread.sleep(waitBefore(round, until));
			lastId = id;
			if (!a.live()) {
				log.info("Availity sandbox: looking again with id {}", id);
			}
			res = send(a, "GET", COVERAGES + "/" + URLEncoder.encode(id, StandardCharsets.UTF_8), null);
		}
	}

	/**
	 * Availity bills every request, so we look again rarely: after 8 seconds, then 16, 32 and 64 (with the default poll-ms),
	 * which is at most 4 looks in two minutes. Most insurers answer within the first wait; the sandbox needs about 8 seconds.
	 */
	private long waitBefore(int round, Instant until) {
		long wait = pollMs << Math.min(round, 6);
		long left = Math.max(0, until.toEpochMilli() - System.currentTimeMillis());
		return Math.max(1, Math.min(wait, left));
	}

	/** Sends the basics. When Availity says this insurer needs more, sends it once more with that, if we have it. */
	private Answer real(Account a, Question q) throws IOException, InterruptedException {
		Map<String, String> have = extra(q);
		for (boolean again = false;; again = true) {
			Map<String, String> form = form(q);
			extras.getOrDefault(q.payerId(), Set.of()).forEach(name -> {
				if (have.get(name) != null) {
					form.put(name, have.get(name));
				}
			});
			try {
				return ask(a, form, q);
			} catch (MissingException ex) {
				List<String> lacking = ex.fields.stream().filter(name -> have.get(name) == null || form.containsKey(name)).toList();
				if (again || !lacking.isEmpty()) {
					return Answer.problem("FIELDS", "This insurer also needs: "
							+ (lacking.isEmpty() ? ex.fields : lacking).stream().map(name -> WORDS.getOrDefault(name, name)).sorted().collect(Collectors.joining(", ")) + ".", false);
				}
				extras.computeIfAbsent(q.payerId(), x -> ConcurrentHashMap.newKeySet()).addAll(ex.fields);
			}
		}
	}

	/** Availity did not send the check to the insurer, because these fields are missing. */
	private static class MissingException extends RuntimeException {
		private final transient Set<String> fields;

		MissingException(Set<String> fields) {
			this.fields = fields;
		}
	}

	/** The fields a refusal says are missing; empty when anything else is wrong too. */
	private static Set<String> missing(JsonNode errors) {
		Set<String> fields = new LinkedHashSet<>();
		for (JsonNode e : errors) {
			if (!"REQUIRED_FIELD_MISSING".equals(text(e, "code")) || !WORDS.containsKey(text(e, "field"))) {
				return Set.of();
			}
			fields.add(text(e, "field"));
		}
		return fields;
	}

	private static Map<String, String> form(Question q) {
		Map<String, String> f = new LinkedHashMap<>();
		f.put("payerIdentifier", q.payerId());
		f.put("providerNpi", q.npi());
		f.put("providerLastName", practice(q.practiceName()));
		f.put("memberIdentifier", q.memberId());
		f.put("patientLastName", q.patient().last());
		f.put("patientFirstName", q.patient().first());
		f.put("patientBirthDate", q.patient().born().toString());
		f.put("subscriberRelationshipCode", q.relation());
		f.put("serviceTypes", "30");
		LocalDate today = LocalDate.now();
		// Insurers answer reliably for today and up to the end of this month
		boolean soon = q.visitOn() != null && q.visitOn().isAfter(today) && q.visitOn().withDayOfMonth(1).equals(today.withDayOfMonth(1));
		f.put("asOfDate", (soon ? q.visitOn() : today).toString());
		return f;
	}

	/** What we can add when an insurer asks for it. */
	private static Map<String, String> extra(Question q) {
		Map<String, String> f = new HashMap<>();
		f.put("providerTaxIdentifier", q.taxId());
		String sex = q.patient().gender();
		f.put("patientGender", "F".equals(sex) ? "Female" : "M".equals(sex) ? "Male" : null);
		f.put("patientState", q.patient().state());
		f.put("groupNumber", q.groupNumber());
		return f;
	}

	/** The practice name with only the characters Availity takes, at most 60. */
	private static String practice(String name) {
		String n = Normalizer.normalize(name == null ? "" : name, Normalizer.Form.NFD).replaceAll("\\p{M}", "").replace('\u2019', '\'')
				.replaceAll("[^a-zA-Z0-9 &,.'()/+-]", " ").replaceAll("-{2,}", "-").replaceAll("\\s+", " ").replaceAll("^[\\s-]+", "").trim();
		n = n.length() > 60 ? n.substring(0, 60).trim() : n;
		return n.isEmpty() ? "Medical Practice" : n;
	}

	private static final Map<String, String> WORDS = Map.ofEntries(Map.entry("providerTaxIdentifier", "practice tax ID (Integrations page)"),
			Map.entry("patientGender", "patient's sex (female or male)"),
			Map.entry("patientState", "patient's state, 2 letters"), Map.entry("groupNumber", "group number"), Map.entry("patientSSN", "patient's Social Security number"),
			Map.entry("submitterIdentifier", "submitter ID"), Map.entry("payerAssignedProviderIdentifier", "the number this insurer gave the practice"),
			Map.entry("providerZipCode", "practice ZIP code"), Map.entry("providerState", "practice state"), Map.entry("providerCity", "practice city"),
			Map.entry("providerSpecialty", "provider specialty"), Map.entry("placeOfServiceCode", "place of service"), Map.entry("cardIssueDate", "date on the insurance card"));

	// ── reading the answer ──────────────────────────────────────────────

	private static Answer answer(JsonNode c, String code, Question q) {
		switch (code) {
			case "7", "13", "14", "15", "18" -> {
				return Answer.problem(code, "15".equals(code) ? "The insurer's system is down for maintenance." : "The insurer is not answering right now.", true);
			}
			case "6", "19" -> {
				return refused(c.path("validationMessages").path(0));
			}
			default -> {
				// 4 complete, 3 complete with some parts missing
			}
		}
		List<JsonNode> plans = new ArrayList<>();
		c.path("plans").forEach(plans::add);
		JsonNode active = plans.stream().filter(p -> active(p) == Boolean.TRUE).findFirst().orElse(null);
		JsonNode plan = active != null ? active : plans.stream().filter(p -> active(p) == Boolean.FALSE).findFirst().orElse(null);
		if (plan == null) {
			return c.path("validationMessages").isEmpty() ? Answer.problem("NONE", "The insurer answered, but did not say if the coverage is active. Call the insurer.", false)
					: refused(c.path("validationMessages").path(0));
		}
		Summary summary = summary(plan);
		if (active == null) {
			return new Answer("INACTIVE", null, null, false, summary);
		}
		LocalDate today = LocalDate.now();
		LocalDate day = !EligibilityConfig.future(q.visitOn()) ? today : q.visitOn();
		if (summary.ends() != null && summary.ends().isBefore(day)) {
			return new Answer("UNCONFIRMED", "ENDS", "The coverage ends before the visit. Ask the patient for the new insurance.", false, summary);
		}
		if (summary.starts() != null && summary.starts().isAfter(day)) {
			return new Answer("UNCONFIRMED", "STARTS", "The coverage starts after the visit.", false, summary);
		}
		return new Answer("ACTIVE", null, null, false, summary);
	}

	/** True, false, or null when the insurer did not say. Codes 1-5 are active and 6-8 inactive in the insurers' standard. */
	private static Boolean active(JsonNode plan) {
		String status = text(plan, "status").toLowerCase(Locale.ROOT);
		String code = text(plan, "statusCode");
		if (status.startsWith("active") || status.isEmpty() && code.matches("[1-5]")) {
			return Boolean.TRUE;
		}
		return status.startsWith("inactive") || status.isEmpty() && code.matches("[6-8]") ? Boolean.FALSE : null;
	}

	private static Answer refused(JsonNode m) {
		String code = text(m, "code");
		String field = text(m, "field");
		String said = text(m, "errorMessage");
		boolean again = "42".equals(code) || "80".equals(code);
		String message = again ? "The insurer is not answering right now." : switch (code) {
			case "71", "58" -> BORN;
			case "72" -> MEMBER;
			case "73", "65" -> NAME;
			case "67", "75", "76", "78" -> "The insurer did not find this person. Check the member ID, name and date of birth.";
			case "41", "43", "45", "50", "51", "52", "53", "97" -> PRACTICE;
			default -> switch (field) {
				case "memberId", "memberIdentifier" -> MEMBER;
				case "patientBirthDate" -> BORN;
				case "patientLastName", "patientFirstName" -> NAME;
				case "providerNpi", "providerTaxId", "providerTaxIdentifier", "providerLastName", "submitterId", "submitterIdentifier", "payerAssignedProviderId" -> PRACTICE;
				default -> "The insurer could not answer" + (said.isEmpty() ? "" : ": " + CrmSupport.truncate(said.replaceAll("[.\\s]+$", ""), 250)) + ". Call the insurer.";
			};
		};
		return Answer.problem(code.isEmpty() ? "ERROR" : CrmSupport.truncate(code, 20), message, again);
	}

	private static final String MEMBER = "The member ID is not right. Check the insurance card.";
	private static final String BORN = "The date of birth is different at the insurer. Check it with the patient.";
	private static final String NAME = "The name is different at the insurer. Use the name on the insurance card.";
	private static final String PRACTICE = "The insurer does not accept checks from this practice yet. Check the practice NPI and tax ID, or call the insurer.";

	/** One amount with where it came from. */
	private record Row(JsonNode benefit, JsonNode x, String network) {
	}

	private static Summary summary(JsonNode plan) {
		Set<String> auth = new LinkedHashSet<>();
		for (JsonNode b : plan.path("benefits")) {
			List<Row> all = new ArrayList<>(rows(b, b.path("statusDetails")));
			b.path("amounts").forEach(kind -> all.addAll(rows(b, kind)));
			if (all.stream().anyMatch(r -> r.x().path("authorizationRequired").asBoolean(false))) {
				auth.add(name(b));
			}
		}
		String name = text(plan, "planName").isEmpty() ? text(plan, "groupName") : text(plan, "planName");
		Set<String> notes = new LinkedHashSet<>();
		for (JsonNode note : plan.path("payerNotes")) {
			String t = note.isTextual() ? note.asText() : text(note, "message");
			if (!t.isBlank()) {
				notes.add(CrmSupport.truncate(t.trim(), 300));
			}
		}
		return new Summary(name.isEmpty() ? null : CrmSupport.truncate(name, 200), date(plan, "coverageStartDate", "eligibilityStartDate"),
				date(plan, "coverageEndDate", "eligibilityEndDate"), lines(plan, "coPayment", true), lines(plan, "coInsurance", true), lines(plan, "deductibles", false),
				lines(plan, "outOfPocket", false), auth.stream().limit(MAX_LINES).toList(), notes.stream().limit(6).toList());
	}

	private static List<Row> rows(JsonNode benefit, JsonNode detail) {
		List<Row> list = new ArrayList<>();
		detail.path("inNetwork").forEach(x -> list.add(new Row(benefit, x, "In network")));
		detail.path("noNetwork").forEach(x -> list.add(new Row(benefit, x, null)));
		detail.path("notApplicableNetwork").forEach(x -> list.add(new Row(benefit, x, null)));
		detail.path("outOfNetwork").forEach(x -> list.add(new Row(benefit, x, "Out of network")));
		return list;
	}

	/** visits: office visits when the insurer lists them. Otherwise the plan's totals. Out-of-network amounts only when there is nothing else. */
	private static List<Line> lines(JsonNode plan, String kind, boolean visits) {
		List<Row> all = new ArrayList<>();
		plan.path("benefits").forEach(b -> all.addAll(rows(b, b.path("amounts").path(kind))));
		List<Row> wanted = all.stream().filter(r -> visits ? OFFICE.contains(text(r.benefit(), "type")) : "30".equals(text(r.benefit(), "type"))).toList();
		List<Row> from = wanted.isEmpty() ? all : wanted;
		List<Row> in = from.stream().filter(r -> !"Out of network".equals(r.network())).toList();
		Set<Line> lines = new LinkedHashSet<>();
		for (Row r : in.isEmpty() ? from : in) {
			JsonNode x = r.x();
			String what = visits ? name(r.benefit()) : clean(text(x, "level"));
			boolean percent = text(x, "units").toLowerCase(Locale.ROOT).contains("percent") || "coInsurance".equals(kind) && text(x, "units").isEmpty();
			String whole = text(x, "total").isEmpty() ? "amount" : "total";
			String period = text(x, whole + "TimePeriod").isEmpty() ? text(x, "amountTimePeriod") : text(x, whole + "TimePeriod");
			add(lines, what, text(x, whole), percent, period, r.network());
			add(lines, what, text(x, "remaining"), percent, "Remaining", r.network());
		}
		return lines.stream().limit(MAX_LINES).toList();
	}

	private static void add(Set<Line> lines, String what, String amount, boolean percent, String period, String network) {
		try {
			BigDecimal n = new BigDecimal(amount.replaceAll("[$,%\\s]", ""));
			// 0.2 and 20 both mean 20%
			String shown = !percent ? "$" + n.toPlainString() : (n.compareTo(BigDecimal.ONE) <= 0 ? n.movePointRight(2) : n).stripTrailingZeros().toPlainString() + "%";
			lines.add(new Line(what, shown, clean(period), network, null));
		} catch (NumberFormatException ex) {
			// no amount here
		}
	}

	private static String name(JsonNode benefit) {
		if ("30".equals(text(benefit, "type"))) {
			return "Most services"; // the insurers call it "Health Benefit Plan Coverage"
		}
		String n = text(benefit, "name");
		return n.isEmpty() ? "Service " + text(benefit, "type") : CrmSupport.truncate(n, 120);
	}

	private static LocalDate date(JsonNode n, String... fields) {
		for (String f : fields) {
			String raw = text(n, f);
			if (raw.length() >= 10) {
				try {
					LocalDate d = LocalDate.parse(raw.substring(0, 10));
					return d.getYear() >= 9000 ? null : d; // 9999-12-31 means "no end date"
				} catch (java.time.DateTimeException ex) {
					// try the next one
				}
			}
		}
		return null;
	}

	private static String clean(String s) {
		return s.isEmpty() ? null : s;
	}

	private static String text(JsonNode n, String field) {
		return n.path(field).asText("").trim();
	}

	private JsonNode read(String body) {
		try {
			return body == null || body.isBlank() ? null : json.readTree(body);
		} catch (IOException ex) {
			return null;
		}
	}

	// ── insurers ────────────────────────────────────────────────────────

	/** Every insurer this account can ask about coverage. Kept for a day. */
	private List<Payer> insurers(Account a) throws IOException, InterruptedException {
		InsurerList list = lists.computeIfAbsent(keys(a), x -> new InsurerList());
		synchronized (list) {
			if (list.at.plus(LIST_AGE).isAfter(Instant.now())) {
				return list.insurers;
			}
			Map<String, Payer> all = new LinkedHashMap<>();
			int seen = 0;
			for (int page = 0; page < 200; page++) {
				HttpResponse<String> res = send(a, "GET", "/api/v1/payer-list?transactionType=270&availability=available&limit=100&offset=" + seen, null);
				JsonNode n = res.statusCode() == 200 ? read(res.body()) : null;
				if (n == null) {
					log.warn("The insurer list was not loaded: HTTP {}", res.statusCode());
					throw new IOException("insurer list");
				}
				for (JsonNode x : n.path("payers")) {
					String id = text(x, "payerIdentifier");
					String name = text(x, "displayName").isEmpty() ? text(x, "name") : text(x, "displayName");
					if (!id.isEmpty()) {
						all.put(id, new Payer(id, CrmSupport.truncate(name.isEmpty() ? id : name, 150)));
					}
				}
				seen += n.path("payers").size();
				if (n.path("payers").isEmpty() || seen >= n.path("totalCount").asInt(0)) {
					break;
				}
			}
			list.insurers = List.copyOf(all.values());
			list.at = Instant.now();
			return list.insurers;
		}
	}

	@Override
	public List<Payer> payers(Account a, String query) {
		String q = query.toLowerCase(Locale.ROOT);
		if (!a.live()) {
			// Test mode: the sandbox's made-up insurers. Every check sends Availity's made-up member anyway.
			return SANDBOX_INSURERS.stream().filter(p -> p.name().toLowerCase(Locale.ROOT).contains(q) || p.id().equalsIgnoreCase(query)).toList();
		}
		try {
			return insurers(a).stream().filter(i -> i.name().toLowerCase(Locale.ROOT).contains(q) || i.id().equalsIgnoreCase(query))
					.sorted(Comparator.comparing((Payer i) -> !i.name().toLowerCase(Locale.ROOT).startsWith(q)).thenComparing(i -> i.name().toLowerCase(Locale.ROOT)))
					.limit(15).toList();
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		} catch (IOException | RefusedException ex) {
			log.warn("Insurer search failed: {}", ex.getClass().getSimpleName());
		}
		throw new ApiException(HttpStatus.BAD_GATEWAY, "The insurer list is not available right now. Try again in a minute.");
	}

	// ── the connection ──────────────────────────────────────────────────

	record Reply(int status, JsonNode body) {
	}

	/** One prior authorization request (FHIR) with a ready body. Sandbox only: never call it with anything about a real patient. */
	Reply priorAuth(Account sandbox, String payerId, String path, String body) {
		if (!"TEST".equals(sandbox.mode())) {
			throw new IllegalStateException("Prior authorization is built for the sandbox only.");
		}
		try {
			HttpResponse<String> res = send(sandbox, "POST", "/api/v1/prior-auth/fhir/r4/" + path, body, payerId);
			return new Reply(res.statusCode(), read(res.body()));
		} catch (RefusedException ex) {
			throw new ApiException(HttpStatus.BAD_GATEWAY, ex.blocked ? "Availity's firewall blocks Utessa's server. Please contact Utessa support."
					: "Availity refused this request. The sandbox keys may be wrong, or they may not be allowed to use prior authorization.");
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new ApiException(HttpStatus.BAD_GATEWAY, "The request was stopped. Try again.");
		} catch (IOException ex) {
			log.warn("Prior authorization request failed: {}", ex.getClass().getSimpleName());
			throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity did not answer. Try again in a minute.");
		}
	}

	/**
	 * Which prior authorization services does this insurer offer this account? Works with live keys too: only the insurer's ID goes out.
	 * Status 401: the keys were not accepted. 0: Availity's firewall stopped us.
	 */
	Reply priorAuthServices(Account a, String payerId) {
		String path = "/api/v1/prior-auth/fhir/r4/cds-services";
		try {
			HttpResponse<String> res = once(a, "GET", path, null, payerId);
			if (res.statusCode() == 401) {
				sessions.remove(keys(a)); // it ended earlier than promised
				res = once(a, "GET", path, null, payerId);
			}
			log.info("Prior authorization access check: HTTP {}", res.statusCode());
			return new Reply(res.statusCode() == 403 && blocked(res) ? 0 : res.statusCode(), read(res.body()));
		} catch (RefusedException ex) {
			return new Reply(ex.blocked ? 0 : 401, null);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new ApiException(HttpStatus.BAD_GATEWAY, "The check was stopped. Try again.");
		} catch (IOException ex) {
			log.warn("Prior authorization access check failed: {}", ex.getClass().getSimpleName());
			throw new ApiException(HttpStatus.BAD_GATEWAY, "Availity did not answer. Try again in a minute.");
		}
	}

	private HttpResponse<String> send(Account a, String method, String path, String form) throws IOException, InterruptedException {
		return send(a, method, path, form, null);
	}

	/** payerId: only prior authorization names the insurer in a header. */
	private HttpResponse<String> send(Account a, String method, String path, String form, String payerId) throws IOException, InterruptedException {
		HttpResponse<String> res = once(a, method, path, form, payerId);
		if (res.statusCode() == 401) {
			sessions.remove(keys(a)); // it ended earlier than promised
			res = once(a, method, path, form, payerId);
		}
		if (res.statusCode() == 401 || res.statusCode() == 403) {
			boolean blocked = blocked(res);
			if (blocked) {
				log.error("Availity's firewall (Cloudflare) blocked this server: HTTP {} for {}. Availity blocks servers outside the US; ask Availity support with the Ray ID.",
						res.statusCode(), path.replaceAll("\\?.*", ""));
			} else {
				log.error("Availity refused the request: HTTP {} for {}.", res.statusCode(), path.replaceAll("\\?.*", ""));
			}
			throw new RefusedException(blocked);
		}
		return res;
	}

	/** Availity's firewall answers with its own web page. */
	private static boolean blocked(HttpResponse<String> res) {
		return res.body() != null && res.body().toLowerCase(Locale.ROOT).contains("cloudflare");
	}

	private HttpResponse<String> once(Account a, String method, String path, String form, String payerId) throws IOException, InterruptedException {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(a.base() + path)).timeout(Duration.ofSeconds(60)).header("Authorization", "Bearer " + token(a))
				.header("Accept", "application/json").header("Content-Type", "application/json"); // on every request, as Availity's own collection sends it
		if (payerId != null) {
			b.header("availity-payer-id", payerId);
		}
		return http.send(b.method(method, form == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(form)).build(),
				HttpResponse.BodyHandlers.ofString());
	}

	private static Keys keys(Account a) {
		return new Keys(a.clientId(), a.clientSecret(), a.scope());
	}

	/** Good for about fifteen minutes; shared by the checks of this account. */
	private String token(Account a) throws IOException, InterruptedException {
		Session session = sessions.computeIfAbsent(keys(a), x -> new Session());
		synchronized (session) {
			if (!Instant.now().isBefore(session.until)) {
				signIn(a, session);
			}
			return session.token;
		}
	}

	private void signIn(Account a, Session session) throws IOException, InterruptedException {
		Map<String, String> form = new LinkedHashMap<>();
		form.put("grant_type", "client_credentials");
		form.put("client_id", a.clientId());
		form.put("client_secret", a.clientSecret());
		if (!a.scope().isEmpty()) {
			form.put("scope", a.scope());
		}
		HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(tokenUrl)).timeout(Duration.ofSeconds(30))
				.header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(encode(form))).build(), HttpResponse.BodyHandlers.ofString());
		JsonNode n = read(res.body());
		if (res.statusCode() >= 500 || res.statusCode() == 429) {
			throw new IOException("token " + res.statusCode());
		}
		if (res.statusCode() >= 300 || n == null || text(n, "access_token").isEmpty()) {
			log.error("Availity sign-in at {} failed: HTTP {} {}", tokenUrl, res.statusCode(), n == null ? "" : text(n, "error"));
			throw new RefusedException(blocked(res));
		}
		session.token = text(n, "access_token");
		session.until = Instant.now().plusSeconds(Math.max(10, n.path("expires_in").asLong(300) - 30));
	}

	/** The check as JSON. Service types go as a list. */
	private String body(Map<String, String> form) {
		Map<String, Object> out = new LinkedHashMap<>(form);
		for (String list : List.of("serviceTypes", "procedureCodes")) {
			if (form.containsKey(list)) {
				out.put(list, List.of(form.get(list)));
			}
		}
		try {
			return json.writeValueAsString(out);
		} catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static String encode(Map<String, String> form) {
		return form.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
				.collect(Collectors.joining("&"));
	}
}
