package com.crm.crm_backend.crm.application;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.crm.infrastructure.PhoneConfigRepository;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;

/** The practice name, phone and fax printed on faxes (from Call handling settings). */
@Component
public class PracticeLetterhead {

	public record Letterhead(String name, String phone, String fax) {
	}

	private final PhoneConfigRepository configs;
	private final OrganizationRepository organizations;

	public PracticeLetterhead(PhoneConfigRepository configs, OrganizationRepository organizations) {
		this.configs = configs;
		this.organizations = organizations;
	}

	public Letterhead of(UUID orgId) {
		Map<String, Object> cfg = configs.findByOrganizationIdAndUserIdIsNull(orgId).map(c -> c.getConfig()).orElse(Map.of());
		String name = text(cfg.get("practiceName"));
		if (name == null) {
			name = organizations.findById(orgId).map(o -> o.getName()).orElse("Medical practice");
		}
		String phone = null;
		if (cfg.get("lines") instanceof List<?> lines) {
			for (Object l : lines) {
				if (phone == null && l instanceof Map<?, ?> m) {
					phone = text(m.get("number"));
				}
			}
		}
		return new Letterhead(name, phone, text(cfg.get("faxNumber")));
	}

	private static String text(Object o) {
		return o == null ? null : CrmSupport.clean(String.valueOf(o));
	}
}
