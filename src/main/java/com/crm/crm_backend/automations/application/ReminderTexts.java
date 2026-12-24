package com.crm.crm_backend.automations.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.crm.crm_backend.shared.exception.ApiException;

/** The wording of the visit reminders: the standard text, or the practice's own with the same blanks. */
public final class ReminderTexts {

	public static final String TWO_DAYS = "text2d";
	public static final String TWO_HOURS = "text2h";
	public static final String VIDEO = "video2d";
	public static final String SUBJECT = "emailSubject";
	public static final String EMAIL = "emailBody";

	private static final String STOP = "Reply STOP to opt out.";
	private static final Pattern BLANK = Pattern.compile("\\{([^{}]*)}");
	private static final Set<String> BLANKS = Set.of("practice", "first name", "date", "day", "time", "practice phone", "practice address");
	private static final Map<String, String> STANDARD = new LinkedHashMap<>();
	private static final int MAX_TEXT = 320;

	static {
		STANDARD.put(TWO_DAYS, "{practice}: Hi {first name}, you have a visit on {date} at {time}. To change it, call {practice phone}. " + STOP);
		STANDARD.put(TWO_HOURS, "{practice}: Reminder, your visit is {day} at {time}. Need help? Call {practice phone}. " + STOP);
		STANDARD.put(VIDEO, "{practice}: Hi {first name}, you have a video visit on {date} at {time}. Your care team will give you the link. "
				+ "Questions? Call {practice phone}. " + STOP);
		STANDARD.put(SUBJECT, "Your visit with {practice} on {date}");
		STANDARD.put(EMAIL, "Hi {first name},\n\nThis is a reminder of your visit:\n\n{date} at {time}\n{practice address}\n\n"
				+ "To change or cancel, please call {practice phone}. Please don't reply to this email with health information.\n\n— {practice}");
	}

	private ReminderTexts() {
	}

	/** Every text, with the practice's own wording where it has one. */
	public static Map<String, String> all(Map<String, String> own) {
		Map<String, String> out = new LinkedHashMap<>(STANDARD);
		if (own != null) {
			own.forEach((k, v) -> {
				if (STANDARD.containsKey(k) && v != null && !v.isBlank()) {
					out.put(k, v);
				}
			});
		}
		return out;
	}

	/** Checks the practice's wording and keeps only what differs from the standard. */
	public static Map<String, String> check(Map<String, String> own) {
		Map<String, String> out = new LinkedHashMap<>();
		all(own).forEach((key, value) -> {
			String text = value.trim();
			Matcher m = BLANK.matcher(text);
			while (m.find()) {
				if (!BLANKS.contains(m.group(1))) {
					throw ApiException.badRequest("Utessa can't fill in {" + m.group(1) + "}. Use only: {" + String.join("}, {", BLANKS.stream().sorted().toList()) + "}.");
				}
			}
			boolean sms = !key.equals(SUBJECT) && !key.equals(EMAIL);
			if (!text.contains("{time}") && !key.equals(SUBJECT)) {
				throw ApiException.badRequest("Keep {time} in every reminder, so the patient knows when to come.");
			}
			if (!key.equals(SUBJECT) && !text.contains(key.equals(TWO_HOURS) ? "{day}" : "{date}")) {
				throw ApiException.badRequest(key.equals(TWO_HOURS) ? "Keep {day} in the 2-hour text. Utessa writes today or tomorrow there." : "Keep {date} in the reminder.");
			}
			if (sms) {
				if (!text.contains("{practice}")) {
					throw ApiException.badRequest("Keep {practice} in every text, so the patient knows who is writing.");
				}
				if (!text.matches("(?is).*\\breply stop\\b.*")) {
					text = text + " " + STOP;
				}
				if (text.matches("(?is).*\\b(reply|text|send)\\s+\"?cancel\\b.*")) {
					throw ApiException.badRequest("Don't ask patients to reply CANCEL. It stops all texts to them. Ask them to call instead.");
				}
			}
			if (text.length() > (sms ? MAX_TEXT : key.equals(SUBJECT) ? 150 : 3000)) {
				throw ApiException.badRequest(sms ? "Keep each text under " + MAX_TEXT + " characters." : "The email is too long.");
			}
			if (!text.equals(STANDARD.get(key))) {
				out.put(key, text);
			}
		});
		return out.isEmpty() ? null : out;
	}

	/** Fills the blanks. A line with only an empty blank is left out. */
	static String fill(String text, Map<String, String> values) {
		String t = values.get("practice address") == null ? text.replaceAll("(?m)^\\{practice address}\\R?", "") : text;
		return BLANK.matcher(t).replaceAll(m -> Matcher.quoteReplacement(values.get(m.group(1)) == null ? "" : values.get(m.group(1))));
	}
}
