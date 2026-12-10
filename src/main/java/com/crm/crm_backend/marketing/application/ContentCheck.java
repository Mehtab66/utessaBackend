package com.crm.crm_backend.marketing.application;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks message text before it goes out and fills in merge fields.
 * <ul>
 * <li>Only minimum-necessary merge fields are allowed (first name, practice name, links).</li>
 * <li>Warns when text may reveal health information (HIPAA).</li>
 * <li>Warns when a "care" message reads like marketing (TCPA dual-purpose rule).</li>
 * <li>Texts always name the practice and say how to opt out; emails always carry the address and an unsubscribe link.</li>
 * </ul>
 */
public final class ContentCheck {

	private ContentCheck() {
	}

	public static final Set<String> FIELDS = Set.of("firstName", "practiceName", "reviewLink");

	private static final Pattern FIELD = Pattern.compile("\\{\\{\\s*([A-Za-z]+)\\s*}}");

	private static final List<String> HEALTH_WORDS = List.of(
			"diagnos", "condition", "cancer", "diabet", "hiv", "aids", "hepatitis", "pregnan", "depress", "anxiety",
			"mental health", "substance", "addiction", "opioid", "std", "sti ", "test result", "lab result", "biopsy",
			"prescription", "medication", "surgery", "chemo", "dialysis", "your treatment", "your procedure", "your condition",
			"blood pressure", "cholesterol", "weight loss program", "fertility", "dementia", "alzheimer");

	private static final List<String> PROMO_WORDS = List.of(
			"% off", "percent off", "discount", "sale", "special offer", "promo", "deal", "limited time", "coupon",
			"free consult", "book now and save", "refer a friend", "gift card", "new service", "now offering");

	public record Issue(String level, String message) {
	}

	public static List<Issue> check(String channel, String purpose, String subject, String body, boolean reviewAllowed) {
		List<Issue> out = new ArrayList<>();
		String text = ((subject == null ? "" : subject + "\n") + (body == null ? "" : body));
		if (body == null || body.isBlank()) {
			out.add(new Issue("ERROR", "Write the message first."));
			return out;
		}
		if ("EMAIL".equals(channel) && (subject == null || subject.isBlank())) {
			out.add(new Issue("ERROR", "Add an email subject."));
		}
		Set<String> unknown = new LinkedHashSet<>();
		Matcher m = FIELD.matcher(text);
		while (m.find()) {
			String f = m.group(1);
			if (!FIELDS.contains(f) || ("reviewLink".equals(f) && !reviewAllowed)) {
				unknown.add(f);
			}
		}
		if (!unknown.isEmpty()) {
			out.add(new Issue("ERROR", "These merge fields are not allowed: " + String.join(", ", unknown)
					+ ". Only {{firstName}} and {{practiceName}} can be used" + (reviewAllowed ? ", plus {{reviewLink}}" : "")
					+ ", so no health details are shared."));
		}
		String lower = text.toLowerCase(Locale.ROOT);
		List<String> health = HEALTH_WORDS.stream().filter(lower::contains).map(String::trim).toList();
		if (!health.isEmpty()) {
			out.add(new Issue("WARNING", "This may reveal health information (" + String.join(", ", health)
					+ "). Texts and emails can be read by others. Keep health details out of the message."));
		}
		List<String> promo = PROMO_WORDS.stream().filter(lower::contains).toList();
		if ("CARE".equals(purpose) && !promo.isEmpty()) {
			out.add(new Issue("ERROR", "This reads like marketing (" + String.join(", ", promo)
					+ "). A care message must not promote anything. Mark the campaign as Marketing instead."));
		}
		if ("SMS".equals(channel)) {
			int len = body.length() + 40;
			if (len > 320) {
				out.add(new Issue("WARNING", "Long text: about " + ((len / 153) + 1) + " text segments. Shorter texts cost less and read better."));
			}
		}
		return out;
	}

	public static boolean hasErrors(List<Issue> issues) {
		return issues.stream().anyMatch(i -> "ERROR".equals(i.level()));
	}

	/** Fills merge fields. Unknown fields are removed. */
	public static String render(String template, String firstName, String practiceName, String reviewLink) {
		if (template == null) {
			return "";
		}
		Matcher m = FIELD.matcher(template);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			String v = switch (m.group(1)) {
				case "firstName" -> firstName == null || firstName.isBlank() ? "there" : firstName;
				case "practiceName" -> practiceName == null ? "" : practiceName;
				case "reviewLink" -> reviewLink == null ? "" : reviewLink;
				default -> "";
			};
			m.appendReplacement(sb, Matcher.quoteReplacement(v));
		}
		m.appendTail(sb);
		return sb.toString().trim();
	}

	/** Every text names the practice and ends with the opt-out line. */
	public static String finishSms(String text, String practiceName) {
		String out = text;
		if (practiceName != null && !practiceName.isBlank()
				&& !out.toLowerCase(Locale.ROOT).contains(practiceName.toLowerCase(Locale.ROOT))) {
			out = practiceName + ": " + out;
		}
		if (!out.toLowerCase(Locale.ROOT).contains("reply stop")) {
			out = out + " Reply STOP to opt out.";
		}
		return out;
	}
}
