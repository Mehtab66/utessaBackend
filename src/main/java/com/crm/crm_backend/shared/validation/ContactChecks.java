package com.crm.crm_backend.shared.validation;

import java.time.LocalDate;
import java.util.regex.Pattern;

/** ZIP, phone, email, date, FTE, hours and pay checks shared by CRM and Operations. */
public final class ContactChecks {

	private static final Pattern ZIP = Pattern.compile("^\\d{5}(-\\d{4})?$");
	private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
	private static final Pattern NUMBER = Pattern.compile("^-?\\d+(\\.\\d+)?$");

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
