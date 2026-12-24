package com.crm.crm_backend.automations.application;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.shared.exception.ApiException;

/** The standard wording of the suggestion emails, and the checks on wording a platform admin writes. */
public final class SuggestionTexts {

	public static final String OVERVIEW = "overview";
	public static final String TRIAL = "trial";
	/** The five modules, then the overview and the email to free accounts. */
	public static final List<String> KINDS = List.of("ops", "crm", "mkt", "tc", "pm", OVERVIEW, TRIAL);
	/** Which module comes first, by the first module they bought. */
	private static final Map<String, List<String>> ORDER = Map.of(
			"crm", List.of("ops", "mkt", "tc", "pm"),
			"ops", List.of("tc", "pm", "crm", "mkt"),
			"mkt", List.of("crm", "ops", "pm", "tc"),
			"tc", List.of("ops", "pm", "crm", "mkt"),
			"pm", List.of("ops", "tc", "crm", "mkt"));
	private static final Pattern BLANK = Pattern.compile("\\{([^{}]*)\\}");
	private static final Set<String> KNOWN = Set.of("first name", "practice", "line", "price", "their modules", "it or them", "other modules", "days");

	public record Text(String subject, String body, Map<String, String> firstLines) {
	}

	private SuggestionTexts() {
	}

	static List<String> order(String firstBought) {
		return ORDER.get(firstBought);
	}

	public static Text standard(String kind) {
		return switch (kind) {
			case "ops" -> module("Keep licenses and vendor BAAs in one place", "Operations", "See which provider licenses expire soon",
					"Track vendor contracts and BAAs", "Keep staff records and documents together", lines(
							"crm", "You already track patients and referrals in Utessa. Operations does the same for your providers, staff and vendors.",
							"mkt", "Marketing helps your practice grow. Operations keeps your providers, staff and vendors in order.",
							"tc", "You already track hours. Operations adds staff records, licenses and documents.",
							"pm", "Operations can create a task in Projects when a credential is due."));
			case "crm" -> module("Keep calls, referrals and visits in one record", "Patient Access", "See who is calling before you answer",
					"Follow each referral until the report comes back", "Call back patients who missed a visit", lines(
							"ops", "Your providers and staff are already in Utessa. Patient Access adds the calls, referrals and visits they handle.",
							"mkt", "Your messages bring people in. Patient Access helps you follow each one until the visit.",
							"tc", "Your team already clocks in with Utessa. Patient Access gives them calls, referrals and visits in the same place.",
							"pm", "Your tasks are already in Utessa. Patient follow-ups can appear beside them with Patient Access."));
			case "mkt" -> module("Bring patients back with texts and emails", "Marketing", "Send text and email campaigns to people who agreed",
					"Ask for reviews after a visit", "Honor every opt-out automatically", lines(
							"crm", "Your leads and patients are already in Utessa. Marketing lets you message the ones who agreed, without a separate list.",
							"ops", "Your practice records are in order. Marketing helps you reach patients and other offices.",
							"tc", "Your team's time is in order. Marketing helps you reach patients who agreed to hear from you.",
							"pm", "You plan the work in Projects. Marketing sends the texts and emails to patients who agreed."));
			case "tc" -> module("From clock-in to payroll file", "Time Clock", "Let staff clock in on the web or on a phone",
					"Approve timesheets and time off", "Download a payroll file for your provider", lines(
							"crm", "Your front desk already works in Utessa. Time Clock lets them clock in there too.",
							"ops", "Your staff records are already in Utessa. Time Clock adds their hours, time off and payroll file.",
							"mkt", "You already reach patients with Utessa. Time Clock takes care of your team's hours.",
							"pm", "You already plan the work. Time Clock adds the hours your team spends at work."));
			case "pm" -> module("Give every task an owner and a date", "Projects", "See all work on one board",
					"Start from ready-made practice templates", "Get reminders before a task is late", lines(
							"crm", "Patient follow-ups can also become tasks in Projects, so your whole team sees them.",
							"ops", "Credentials that are due in Operations can become tasks in Projects, with an owner and a date.",
							"mkt", "Plan the work behind each campaign in Projects, with an owner and a date.",
							"tc", "You know who is working. Projects shows what each person is working on."));
			case OVERVIEW -> new Text("What else Utessa can do for {practice}", """
					Hi {first name},

					You use {their modules} today. These work with {it or them}:

					{other modules}

					Add only what you need.""", null);
			case TRIAL -> new Text("Try Utessa free for {days} days", """
					Hi {first name},

					You can try Utessa free for {days} days. You don't need a card to start.

					If you do nothing when the trial ends, you will not be charged.""", null);
			default -> throw new IllegalArgumentException(kind);
		};
	}

	private static Text module(String subject, String name, String a, String b, String c, Map<String, String> lines) {
		return new Text(subject, "Hi {first name},\n\n{line}\n\nWith " + name + " you can:\n• " + a + "\n• " + b + "\n• " + c
				+ "\n\nPrice for {practice}: {price}. You can remove it at any time.", lines);
	}

	private static Map<String, String> lines(String... pairs) {
		Map<String, String> out = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) {
			out.put(pairs[i], pairs[i + 1]);
		}
		return out;
	}

	/** One line of the overview. */
	static String summary(BillingModule m) {
		return "• " + switch (m) {
			case OPERATIONS -> "Operations: licenses, staff, vendors and documents";
			case CRM -> "Patient Access: calls, referrals and visits";
			case MARKETING -> "Marketing: texts, emails and reviews";
			case TIME_CLOCK -> "Time Clock: hours, time off and payroll";
			case PROJECTS -> "Projects: tasks, templates and reminders";
		};
	}

	static String button(String kind) {
		return switch (kind) {
			case OVERVIEW -> "Compare modules";
			case TRIAL -> "Start free trial";
			default -> "See " + BillingModule.fromKey(kind).orElseThrow().label();
		};
	}

	/** Fills the blanks. A line with a blank that has no value (the price can't be read) is left out. */
	static String fill(String text, Map<String, String> values) {
		StringBuilder out = new StringBuilder();
		for (String line : text.split("\n", -1)) {
			Matcher m = BLANK.matcher(line);
			StringBuilder done = new StringBuilder();
			boolean keep = true;
			while (m.find()) {
				String v = values.get(m.group(1));
				keep &= v != null;
				m.appendReplacement(done, Matcher.quoteReplacement(v == null ? "" : v));
			}
			if (keep) {
				out.append(m.appendTail(done)).append('\n');
			}
		}
		return out.toString().replaceAll("\n{3,}", "\n\n").strip();
	}

	public static Text check(String kind, Text t) {
		String subject = t.subject() == null ? "" : t.subject().strip();
		String body = t.body() == null ? "" : t.body().replace("\r\n", "\n").strip();
		if (subject.isEmpty() || body.isEmpty()) {
			throw ApiException.badRequest("Write a subject and a text.");
		}
		if (subject.length() > 150 || subject.contains("\n") || body.length() > 4000) {
			throw ApiException.badRequest("Keep the subject under 150 characters on one line, and the text under 4000.");
		}
		blanks(subject, Set.of("first name", "practice", "days"));
		blanks(body, KNOWN);
		Map<String, String> standard = standard(kind).firstLines();
		Map<String, String> lines = null;
		if (standard != null) {
			lines = new LinkedHashMap<>();
			for (String have : standard.keySet()) {
				String line = t.firstLines() == null || t.firstLines().get(have) == null ? "" : t.firstLines().get(have).strip();
				if (line.isEmpty() || line.length() > 400 || line.contains("\n")) {
					throw ApiException.badRequest("Write every first line, each under 400 characters.");
				}
				blanks(line, Set.of());
				lines.put(have, line);
			}
		}
		return new Text(subject, body, lines);
	}

	private static void blanks(String text, Set<String> allowed) {
		Matcher m = BLANK.matcher(text);
		while (m.find()) {
			if (!allowed.contains(m.group(1))) {
				throw ApiException.badRequest("Utessa can't fill in {" + m.group(1) + "} there.");
			}
		}
	}
}
