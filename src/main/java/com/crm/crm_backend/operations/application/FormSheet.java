package com.crm.crm_backend.operations.application;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.crm.crm_backend.operations.application.ApplicationFile.Facts;
import com.crm.crm_backend.operations.application.PayerForms.Choices;
import com.crm.crm_backend.operations.application.PracticeGroups.GroupResponse;
import com.crm.crm_backend.operations.domain.StaffMember;

/** One form while it is being filled: the boxes, and which answers are not there. */
final class FormSheet {

	private static final DateTimeFormatter US = DateTimeFormatter.ofPattern("MM/dd/yyyy");

	final Map<String, String> boxes = new LinkedHashMap<>();
	final List<String> missing = new ArrayList<>();
	/** What Utessa leaves empty on purpose. */
	final List<String> byHand = new ArrayList<>();

	void put(String box, Object v) {
		if (!blank(v)) {
			boxes.put(box, v instanceof LocalDate d ? US.format(d) : v.toString().trim());
		}
	}

	void need(String box, Object v, String label) {
		if (blank(v)) {
			missing.add(label);
		}
		put(box, v);
	}

	static boolean blank(Object v) {
		return v == null || v.toString().isBlank();
	}

	/** Where the payer writes to the provider. */
	static Map<String, Object> mail(Facts f, GroupResponse g, Choices c) {
		StaffMember m = f.member();
		if ("HOME".equals(c.mailTo())) {
			Map<String, Object> home = new LinkedHashMap<>();
			home.put("street", m.getStreet());
			home.put("suite", m.getApt());
			home.put("city", m.getCity());
			home.put("state", m.getState());
			home.put("zip", m.getZip());
			home.put("phone", m.getMobilePhone());
			return home;
		}
		if ("GROUP".equals(c.mailTo())) {
			return g == null ? Map.of() : g.vals();
		}
		return f.places().isEmpty() ? Map.of() : f.places().get(0).vals();
	}

	static String initial(String v) {
		return blank(v) ? null : v.trim().substring(0, 1).toUpperCase(Locale.ROOT);
	}
}
