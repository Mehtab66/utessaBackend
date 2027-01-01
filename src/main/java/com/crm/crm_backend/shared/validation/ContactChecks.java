package com.crm.crm_backend.shared.validation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** ZIP, phone, email, date, FTE, hours and pay checks shared by CRM and Operations. */
public final class ContactChecks {

	private static final Pattern ZIP = Pattern.compile("^\\d{5}(-\\d{4})?$");
	private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
	private static final Pattern NUMBER = Pattern.compile("^-?\\d+(\\.\\d+)?$");
	private static final Pattern NPI = Pattern.compile("^\\d{10}$");
	private static final Pattern DEA = Pattern.compile("^[A-Za-z]{2}\\d{7}$");
	private static final Pattern ICD10 = Pattern.compile("^[A-TV-Z][0-9][0-9A-Z](\\.[0-9A-Z]{1,4})?$", Pattern.CASE_INSENSITIVE);
	private static final Pattern MRN = Pattern.compile("^[A-Za-z0-9-]{1,100}$");
	private static final Pattern WEBSITE = Pattern.compile("^(https?://)?([A-Za-z0-9-]+\\.)+[A-Za-z]{2,}(/.*)?$");
	private static final Pattern TAX_ID = Pattern.compile("^\\d{9}$");
	private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
	private static final Set<String> STATES = Set.of(
			"AL", "AK", "AZ", "AR", "CA", "CO", "CT", "DE", "DC", "FL", "GA", "HI", "ID", "IL", "IN", "IA", "KS", "KY",
			"LA", "ME", "MD", "MA", "MI", "MN", "MS", "MO", "MT", "NE", "NV", "NH", "NJ", "NM", "NY", "NC", "ND", "OH",
			"OK", "OR", "PA", "PR", "RI", "SC", "SD", "TN", "TX", "UT", "VT", "VA", "WA", "WV", "WI", "WY");

	private ContactChecks() {
	}

	public static String zipError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (!ZIP.matcher(raw).matches()) {
			return label + " must be 5 digits, or 5 digits plus 4 (12345 or 12345-6789).";
		}
		return "";
	}

	public static String phoneError(String value, boolean required, String label, boolean allowExtension) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (raw.chars().anyMatch(Character::isLetter)) {
			return "Enter a valid " + label.toLowerCase() + " with 10 digits.";
		}
		String digits = raw.replaceAll("[^0-9]", "");
		if (digits.length() == 11 && digits.startsWith("1")) {
			digits = digits.substring(1);
		}
		if (allowExtension) {
			return digits.length() < 10 ? "Enter a valid " + label.toLowerCase() + " with 10 digits." : "";
		}
		return digits.length() == 10 ? "" : "Enter a valid " + label.toLowerCase() + " with 10 digits.";
	}

	public static String emailError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (!EMAIL.matcher(raw).matches()) {
			return label + " is not valid.";
		}
		return "";
	}

	public static String dateOfBirthError(LocalDate value, String label) {
		if (value == null) {
			return "";
		}
		if (value.isAfter(LocalDate.now())) {
			return label + " cannot be in the future.";
		}
		if (value.getYear() < 1900) {
			return label + " must be in 1900 or later.";
		}
		if (value.isBefore(LocalDate.now().minusYears(120))) {
			return label + " cannot be more than 120 years ago.";
		}
		return "";
	}

	public static String stateError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (!STATES.contains(raw.toUpperCase(Locale.US))) {
			return "Choose a state from the list.";
		}
		return "";
	}

	public static String npiError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (!NPI.matcher(raw).matches() || !validNpi(raw)) {
			return "The NPI is not valid.";
		}
		return "";
	}

	/** The last digit of an NPI is a check digit (Luhn, with 80840 in front). */
	public static boolean validNpi(String npi) {
		if (npi == null || !npi.matches("[12]\\d{9}")) {
			return false;
		}
		int sum = 24;
		for (int i = 0; i < 10; i++) {
			int d = npi.charAt(9 - i) - '0';
			if (i % 2 == 1) {
				d = d * 2 > 9 ? d * 2 - 9 : d * 2;
			}
			sum += d;
		}
		return sum % 10 == 0;
	}

	public static String deaError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (!DEA.matcher(raw).matches()) {
			return label + " must be 2 letters followed by 7 digits.";
		}
		return "";
	}

	public static String icd10Error(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		for (String part : raw.split("[,;\\s]+")) {
			if (part.isBlank()) {
				continue;
			}
			if (!ICD10.matcher(part).matches()) {
				return label + " must be a valid ICD-10 code, such as M54.5.";
			}
		}
		return "";
	}

	public static String mrnError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (raw.length() > 100) {
			return "MRN can be at most 100 characters.";
		}
		if (!MRN.matcher(raw).matches()) {
			return "MRN can only contain letters, digits and dashes.";
		}
		return "";
	}

	public static String taxIdError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		String digits = raw.replace("-", "").replace(" ", "");
		if (!TAX_ID.matcher(digits).matches()) {
			return label + " must be 9 digits.";
		}
		return "";
	}

	public static String ipError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		var m = IPV4.matcher(raw);
		if (m.matches()) {
			for (int i = 1; i <= 4; i++) {
				int n = Integer.parseInt(m.group(i));
				if (n > 255) {
					return "Enter a valid " + label.toLowerCase() + ", such as 192.168.1.10.";
				}
			}
			return "";
		}
		if (raw.contains(":")) {
			try {
				java.net.InetAddress addr = java.net.InetAddress.getByName(raw);
				if (addr instanceof java.net.Inet6Address) {
					return "";
				}
			} catch (java.net.UnknownHostException ignored) {
				// Fall through to the same message as a bad IPv4 value.
			}
		}
		return "Enter a valid " + label.toLowerCase() + ", such as 192.168.1.10.";
	}

	public static String websiteError(String value, boolean required, String label) {
		String raw = value == null ? "" : value.trim();
		if (raw.isEmpty()) {
			return required ? label + " is required." : "";
		}
		if (!WEBSITE.matcher(raw).matches()) {
			return "Enter a valid website, such as https://example.com.";
		}
		return "";
	}

	public static String notPastDateError(LocalDate value, String label) {
		if (value == null) {
			return "";
		}
		if (value.isBefore(LocalDate.now())) {
			return label + " cannot be in the past.";
		}
		return "";
	}

	public static String notFutureDateError(LocalDate value, String label) {
		if (value == null) {
			return "";
		}
		if (value.isAfter(LocalDate.now())) {
			return label + " cannot be in the future.";
		}
		return "";
	}

	public static String moneyError(BigDecimal value, String label) {
		return moneyError(value, label, new BigDecimal("9999999.99"));
	}

	public static String moneyError(BigDecimal value, String label, BigDecimal max) {
		if (value == null) {
			return "";
		}
		if (value.signum() < 0) {
			return label + " cannot be negative.";
		}
		if (max != null && value.compareTo(max) > 0) {
			return "Enter an amount up to " + max.toPlainString() + ".";
		}
		return "";
	}

	public static String wholeNumberError(Integer value, int min, Integer max, String label) {
		if (value == null) {
			return "";
		}
		if (value < min) {
			return min <= 0 ? label + " cannot be negative." : label + " must be at least " + min + ".";
		}
		if (max != null && value > max) {
			return label + " cannot be more than " + max + ".";
		}
		return "";
	}

	public static String joiningDateError(LocalDate value, boolean required, String label) {
		if (value == null) {
			return required ? label + " is required." : "";
		}
		if (value.getYear() < 1950) {
			return label + " must be in 1950 or later.";
		}
		if (value.isAfter(LocalDate.now().plusYears(2))) {
			return label + " cannot be more than 2 years from today.";
		}
		return "";
	}

	public static String expiryDateError(LocalDate value, String label) {
		if (value == null) {
			return "";
		}
		if (value.getYear() < 1950 || value.getYear() > 2100) {
			return label + " must be between 1950 and 2100.";
		}
		return "";
	}

	public static String fteError(String value, String label) {
		return rangedNumber(value, label, 0, 2.0, label + " cannot be more than 2.");
	}

	public static String hoursError(String value, String label) {
		return rangedNumber(value, label, 0, 80.0, label + " cannot be more than 80.");
	}

	public static String payError(String value, String label) {
		return rangedNumber(value, label, 0, null, null);
	}

	private static String rangedNumber(String value, String label, double min, Double max, String maxMessage) {
		String raw = value == null ? "" : value.trim().replace("$", "").replace(",", "");
		if (raw.isEmpty()) {
			return "";
		}
		if (!NUMBER.matcher(raw).matches()) {
			return label + " must be a number.";
		}
		double n = Double.parseDouble(raw);
		if (n < min) {
			return label + " cannot be negative.";
		}
		if (max != null && n > max) {
			return maxMessage;
		}
		return "";
	}
}
