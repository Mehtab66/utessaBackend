package com.crm.crm_backend.marketing.application;

/** Sends one marketing email. The real one uses the app's mail server; tests replace it. */
public interface MailGateway {

	/** status: SENT or FAILED. */
	record Result(String status, String error) {
	}

	Result send(String to, String fromName, String replyTo, String subject, String html, String text, String unsubscribeUrl);
}
