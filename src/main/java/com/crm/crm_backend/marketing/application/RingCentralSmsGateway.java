package com.crm.crm_backend.marketing.application;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.crm.application.RingCentralService;
import com.crm.crm_backend.crm.domain.PhoneMessage;
import com.crm.crm_backend.crm.infrastructure.MessageRepository;

/**
 * Sends marketing texts the same way as the CRM Texts tab: the message is saved in the patient's
 * text thread (so staff see it and replies land in one place) and delivered through RingCentral.
 */
@Component
public class RingCentralSmsGateway implements SmsGateway {

	private static final Logger log = LoggerFactory.getLogger(RingCentralSmsGateway.class);

	private final MessageRepository messages;
	private final RingCentralService ringCentral;

	public RingCentralSmsGateway(MessageRepository messages, RingCentralService ringCentral) {
		this.messages = messages;
		this.ringCentral = ringCentral;
	}

	@Override
	public Result send(UUID orgId, UUID patientId, String contactName, String phone, String text, UUID senderUserId) {
		PhoneMessage m = new PhoneMessage();
		m.setOrganizationId(orgId);
		m.setPatientId(patientId);
		m.setPhone(phone);
		m.setPhoneNormalized(MktSupport.normalizePhone(phone));
		m.setContactName(contactName);
		m.setDirection("OUT");
		m.setBody(text);
		m.setStatus("QUEUED");
		m.setSentByUserId(senderUserId);
		m.setSentByName("Marketing");
		m = messages.save(m);
		try {
			ringCentral.deliver(m, senderUserId);
		} catch (RuntimeException e) {
			log.warn("Marketing text not delivered: {}", e.getMessage());
			return new Result("FAILED", m.getId(), MktSupport.truncate(e.getMessage(), 400));
		}
		String status = m.getStatus();
		if ("SENT".equals(status) || "DELIVERED".equals(status)) {
			return new Result("SENT", m.getId(), null);
		}
		if ("FAILED".equals(status)) {
			return new Result("FAILED", m.getId(), "The phone company refused this text.");
		}
		return new Result("QUEUED", m.getId(), "Waiting for a connected RingCentral text line.");
	}
}
