package com.crm.crm_backend.calendar.application;

import java.util.UUID;

import com.crm.crm_backend.calendar.application.GoogleCalendarService.CallbackResult;

/**
 * Finishes connecting a shared team mailbox (Inbox phase 3). Google and Microsoft send every sign-in back to the
 * calendar callback addresses, so the calendar services hand team sign-ins over to the mail module through this.
 */
public interface TeamMailConnector {

	/** Signed-state prefixes of a team mailbox sign-in. */
	String GOOGLE_STATE = "gteam";
	String MICROSOFT_STATE = "mteam";

	CallbackResult connectTeamMailbox(String provider, UUID orgId, UUID userId, String code);
}
