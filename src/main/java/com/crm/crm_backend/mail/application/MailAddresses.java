package com.crm.crm_backend.mail.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

/** Email address helpers. Address lists are stored as "Name <email>" lines. */
public final class MailAddresses {

	private MailAddresses() {
	}

	public record Address(String name, String email) {
	}

	/** Parses a header such as {@code "Dana Lee" <dana@x.com>, bo@y.com}. Bad entries are skipped. */
	public static List<Address> parse(String header) {
		List<Address> out = new ArrayList<>();
		if (header == null || header.isBlank()) {
			return out;
		}
		try {
			for (InternetAddress a : InternetAddress.parseHeader(header, false)) {
				if (a.getAddress() != null && a.getAddress().contains("@")) {
					out.add(new Address(blankToNull(a.getPersonal()), a.getAddress().trim().toLowerCase(Locale.ROOT)));
				}
			}
		} catch (AddressException ex) {
			// Fall back to anything that looks like an address.
			for (String part : header.split("[,;]")) {
				String p = part.trim();
				int lt = p.indexOf('<');
				int gt = p.indexOf('>');
				String email = lt >= 0 && gt > lt ? p.substring(lt + 1, gt) : p;
				if (email.contains("@")) {
					out.add(new Address(lt > 0 ? blankToNull(p.substring(0, lt).replace("\"", "").trim()) : null,
							email.trim().toLowerCase(Locale.ROOT)));
				}
			}
		}
		return out;
	}

	public static String display(String name, String email) {
		if (name == null || name.isBlank()) {
			return email == null ? "" : email;
		}
		return email == null ? name : name + " <" + email + ">";
	}

	/** Stored form: one "Name <email>" per line. */
	public static String join(List<Address> list) {
		if (list.isEmpty()) {
			return null;
		}
		List<String> lines = new ArrayList<>();
		for (Address a : list) {
			lines.add(display(a.name(), a.email()));
		}
		return String.join("\n", lines);
	}

	public static List<String> lines(String stored) {
		if (stored == null || stored.isBlank()) {
			return List.of();
		}
		return List.of(stored.split("\n"));
	}

	/** The addresses in a stored list. */
	public static List<String> emailsOf(String stored) {
		List<String> out = new ArrayList<>();
		for (String line : lines(stored)) {
			int lt = line.lastIndexOf('<');
			int gt = line.lastIndexOf('>');
			String email = lt >= 0 && gt > lt ? line.substring(lt + 1, gt) : line.trim();
			if (email.contains("@")) {
				out.add(email.toLowerCase(Locale.ROOT));
			}
		}
		return out;
	}

	private static String blankToNull(String v) {
		return v == null || v.isBlank() ? null : v.trim();
	}
}
