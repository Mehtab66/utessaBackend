package com.crm.crm_backend.shared.validation;

import java.util.regex.Pattern;

import com.crm.crm_backend.shared.exception.ApiException;

/**
 * First-name and last-name rules shared by signup, invites, patients, staff, and imports.
 * Existing stored names are left unchanged until a write sends a new value.
 */
public final class PersonNames {

	public static final int MAX_LENGTH = 50;

	private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\t\\n\\r]]");
	private static final Pattern WHITESPACE = Pattern.compile("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+");
	private static final Pattern LETTER = Pattern.compile("\\p{L}");
	private static final Pattern ALLOWED = Pattern.compile("^[\\p{L} .'\u2019-]+$");
	private static final Pattern REPEATED_PUNCT = Pattern.compile("[.'\u2019-]{2}");
	private static final Pattern PUNCT_AFTER_SPACE = Pattern.compile(" [.'\u2019-]");
	private static final Pattern HYPHEN_OR_APOSTROPHE_BEFORE_SPACE = Pattern.compile("['\u2019-] ");
	private static final Pattern TRAILING_HYPHEN_OR_APOSTROPHE = Pattern.compile("[-'\u2019]$");
	private static final Pattern HYPHEN_OR_APOSTROPHE_NOT_BEFORE_LETTER = Pattern.compile("['\u2019-](?!\\p{L})");

	private PersonNames() {
	}

	public static String normalize(String value) {
		if (value == null) {
			return "";
		}
		return WHITESPACE.matcher(value).replaceAll(" ").trim();
	}

	public static String error(String value, boolean required, String label) {
		String raw = value == null ? "" : value;
		if (CONTROL.matcher(raw).find()) {
			return label + " cannot include control characters.";
		}
		String name = normalize(raw);
		if (name.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (name.length() > MAX_LENGTH) {
			return label + " must be " + MAX_LENGTH + " characters or fewer.";
		}
		int first = name.codePointAt(0);
		if (!LETTER.matcher(new String(Character.toChars(first))).find()) {
			return label + " must start with a letter.";
		}
		if (TRAILING_HYPHEN_OR_APOSTROPHE.matcher(name).find()) {
			return label + " cannot end with a hyphen or apostrophe.";
		}
		if (!ALLOWED.matcher(name).matches()) {
			return label + " can include letters, spaces, hyphens, apostrophes, and periods.";
		}
		if (REPEATED_PUNCT.matcher(name).find()) {
			return label + " cannot include repeated punctuation.";
		}
		if (PUNCT_AFTER_SPACE.matcher(name).find()
				|| HYPHEN_OR_APOSTROPHE_BEFORE_SPACE.matcher(name).find()
				|| HYPHEN_OR_APOSTROPHE_NOT_BEFORE_LETTER.matcher(name).find()) {
			return label + " can include letters, spaces, hyphens, apostrophes, and periods.";
		}
		return "";
	}

	public static boolean isValid(String value, boolean required) {
		return error(value, required, "Name").isEmpty();
	}

	public static String require(String value, boolean required, String label) {
		String message = error(value, required, label);
		if (!message.isEmpty()) {
			throw ApiException.badRequest(message);
		}
		String name = normalize(value);
		return name.isEmpty() ? null : name;
	}

	public static String requireFullName(String value, String label) {
		String raw = value == null ? "" : value;
		if (CONTROL.matcher(raw).find()) {
			throw ApiException.badRequest(label + " cannot include control characters.");
		}
		String full = normalize(raw);
		if (full.isEmpty()) {
			throw ApiException.badRequest(label + " is required.");
		}
		int space = full.indexOf(' ');
		String first = space < 0 ? full : full.substring(0, space);
		String last = space < 0 ? "" : full.substring(space + 1);
		require(first, true, "First name");
		require(last, false, "Last name");
		return last.isEmpty() ? first : first + " " + last;
	}

	public static String compose(String firstName, String lastName) {
		String first = normalize(firstName);
		String last = normalize(lastName);
		if (first.isEmpty()) {
			return last.isEmpty() ? "" : last;
		}
		return last.isEmpty() ? first : first + " " + last;
	}
}
