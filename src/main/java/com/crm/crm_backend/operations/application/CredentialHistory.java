package com.crm.crm_backend.operations.application;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.operations.api.dto.StaffDtos.CredentialChangeResponse;
import com.crm.crm_backend.operations.domain.CredentialChange;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.CredentialChangeRepository;

/** Remembers who changed a credential, with the old and the new value. */
@Component
public class CredentialHistory {

	private final CredentialChangeRepository changes;

	public CredentialHistory(CredentialChangeRepository changes) {
		this.changes = changes;
	}

	/** The credentials as they are now, by name. Take one before and one after a change. */
	static Map<String, String> snapshot(StaffMember m) {
		Map<String, String> s = new LinkedHashMap<>();
		s.put("License type", m.getLicenseType());
		s.put("License number", m.getLicenseNumber());
		s.put("License state", m.getLicenseState());
		s.put("License expiration", text(m.getLicenseExpiresOn()));
		s.put("DEA number", mask(m.getDeaNumber()));
		s.put("DEA expiration", text(m.getDeaExpiresOn()));
		s.put("NPI", m.getNpi());
		s.put("Taxonomy code", m.getTaxonomyCode());
		s.put("CAQH ID", m.getCaqhId());
		s.put("Board status", m.getBoardStatus());
		s.put("Certifying board", m.getBoardName());
		s.put("Board expiration", text(m.getBoardExpiresOn()));
		int i = 0;
		for (Map<String, Object> c : m.getCredentialsJson() == null ? List.<Map<String, Object>>of() : m.getCredentialsJson()) {
			i++;
			String type = text(c.get("type"));
			String label = text(c.get("label")) != null ? text(c.get("label")) : type != null ? type : "Credential " + i;
			String number = text(c.get("number"));
			if ("Controlled substances".equals(c.get("group"))) {
				number = mask(number);
			}
			String expires = text(c.get("expiresOn"));
			String value = String.join(", ", java.util.stream.Stream.of(number, text(c.get("state")), expires == null ? null : "expires " + expires)
					.filter(Objects::nonNull).toList());
			// Two with the same name (two states, for example) stay apart
			String key = label;
			for (int n = 2; s.containsKey(key); n++) {
				key = label + " (" + n + ")";
			}
			s.put(key, value.isEmpty() ? "on file" : value);
		}
		return s;
	}

	/** The numbers themselves decide if the DEA number changed: two numbers can look the same once masked. */
	void save(StaffMember m, Map<String, String> before, String deaBefore, String by) {
		Map<String, String> after = snapshot(m);
		Set<String> fields = new LinkedHashSet<>(before.keySet());
		fields.addAll(after.keySet());
		for (String field : fields) {
			String a = before.get(field);
			String b = after.get(field);
			if (Objects.equals(a, b) && !("DEA number".equals(field) && !Objects.equals(deaBefore, m.getDeaNumber()))) {
				continue;
			}
			CredentialChange c = new CredentialChange();
			c.setOrganizationId(m.getOrganizationId());
			c.setStaffId(m.getId());
			c.setField(field.length() > 200 ? field.substring(0, 200) : field);
			c.setOldValue(a);
			c.setNewValue(b);
			c.setChangedBy(by);
			changes.save(c);
		}
	}

	void record(StaffMember m, String field, String oldValue, String newValue, String by) {
		CredentialChange c = new CredentialChange();
		c.setOrganizationId(m.getOrganizationId());
		c.setStaffId(m.getId());
		c.setField(field == null ? "Change" : field.length() > 200 ? field.substring(0, 200) : field);
		c.setOldValue(oldValue);
		c.setNewValue(newValue);
		c.setChangedBy(by);
		changes.save(c);
	}

	List<CredentialChangeResponse> of(UUID org, UUID staffId) {
		return changes.findByOrganizationIdAndStaffIdOrderByCreatedAtDesc(org, staffId).stream()
				.map(c -> new CredentialChangeResponse(c.getId(), c.getField(), c.getOldValue(), c.getNewValue(), c.getChangedBy(), c.getCreatedAt())).toList();
	}

	static String mask(String v) {
		return v == null || v.isBlank() ? null : v.length() < 5 ? "•••••" : v.substring(0, 2) + "•••••" + v.substring(v.length() - 2);
	}

	private static String text(Object v) {
		return v == null || v.toString().isBlank() ? null : v.toString().trim();
	}
}
