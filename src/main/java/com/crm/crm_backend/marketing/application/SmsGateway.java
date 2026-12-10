package com.crm.crm_backend.marketing.application;

import java.util.UUID;

/** Sends one text. The real one goes through the practice's RingCentral line; tests replace it. */
public interface SmsGateway {

	/** status: SENT, QUEUED (no phone line connected yet) or FAILED. */
	record Result(String status, UUID phoneMessageId, String error) {
	}

	Result send(UUID orgId, UUID patientId, String contactName, String phone, String text, UUID senderUserId);
}
