package com.crm.crm_backend.crm.domain;

/**
 * Steps of a referral. Outgoing (OUTBOUND) and incoming (INBOUND) referrals use different steps;
 * {@link #label} gives the words staff see for each. COMPLETED means closed.
 */
public enum ReferralStatus {
	/* incoming */
	RECEIVED,
	IN_REVIEW,
	INSURANCE_VERIFICATION,
	AUTHORIZATION_PENDING,
	CONTACTING_PATIENT,
	/* outgoing */
	DRAFT,
	SENT,
	DELIVERED,
	FAX_FAILED,
	ACCEPTED,
	UNREACHABLE,
	REPORT_RECEIVED,
	/* both */
	NEEDS_INFO,
	SCHEDULED,
	NO_SHOW,
	SEEN,
	COMPLETED,
	DECLINED,
	CANCELLED;

	public String label() {
		return switch (this) {
			case RECEIVED -> "New";
			case IN_REVIEW -> "In review";
			case INSURANCE_VERIFICATION -> "Checking insurance";
			case AUTHORIZATION_PENDING -> "Waiting for authorization";
			case CONTACTING_PATIENT -> "Contacting patient";
			case DRAFT -> "Draft";
			case SENT -> "Sent";
			case DELIVERED -> "Delivered";
			case FAX_FAILED -> "Fax failed";
			case ACCEPTED -> "Accepted";
			case UNREACHABLE -> "Could not reach patient";
			case REPORT_RECEIVED -> "Report received";
			case NEEDS_INFO -> "Needs information";
			case SCHEDULED -> "Scheduled";
			case NO_SHOW -> "No-show";
			case SEEN -> "Seen";
			case COMPLETED -> "Closed";
			case DECLINED -> "Declined";
			case CANCELLED -> "Cancelled";
		};
	}
}
