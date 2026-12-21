package com.crm.crm_backend.crm.application;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Referral;

/** How many business days each step may take before it counts as late, and the next step in plain words. */
@Component
public class ReferralTimes {

	/** answerDays: wait for an answer. scheduleDays: accepted to booked. reportDays: visit to report. newDays: answer a new incoming referral. */
	public record Times(int answerDays, int scheduleDays, int reportDays, int newDays) {
	}

	public static final Times DEFAULTS = new Times(2, 5, 7, 2);

	private final JdbcTemplate jdbc;

	public ReferralTimes(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public Times get(UUID orgId) {
		List<Times> rows = jdbc.query("SELECT * FROM crm_referral_settings WHERE organization_id = ?",
				(rs, i) -> new Times(rs.getInt("answer_days"), rs.getInt("schedule_days"), rs.getInt("report_days"), rs.getInt("new_days")), orgId);
		return rows.isEmpty() ? DEFAULTS : rows.get(0);
	}

	public Times save(UUID orgId, Times t) {
		jdbc.update("INSERT INTO crm_referral_settings (organization_id, answer_days, schedule_days, report_days, new_days) VALUES (?, ?, ?, ?, ?) "
				+ "ON CONFLICT (organization_id) DO UPDATE SET answer_days = EXCLUDED.answer_days, schedule_days = EXCLUDED.schedule_days, "
				+ "report_days = EXCLUDED.report_days, new_days = EXCLUDED.new_days, updated_at = NOW()",
				orgId, t.answerDays(), t.scheduleDays(), t.reportDays(), t.newDays());
		return t;
	}

	/** When the referral's current step should be done. Null when nothing is left to do. */
	public LocalDate dueOn(Referral r) {
		if (!r.isOpen()) {
			return null;
		}
		Times t = get(r.getOrganizationId() == null ? com.crm.crm_backend.shared.tenant.TenantContext.requireOrganizationId() : r.getOrganizationId());
		boolean urgent = r.getPriority() == Priority.URGENT;
		boolean out = r.isOutbound();
		LocalDate today = LocalDate.now();
		return switch (r.getStatus()) {
			case DRAFT -> urgent ? today : plus(today, 1);
			case RECEIVED, IN_REVIEW -> urgent ? today : plus(today, t.newDays());
			case FAX_FAILED -> today;
			case SENT -> plus(today, r.getSentHow() == null || urgent ? 1 : t.answerDays());
			case DECLINED, NO_SHOW, UNREACHABLE, CONTACTING_PATIENT -> plus(today, 1);
			case DELIVERED -> plus(today, urgent ? 1 : t.answerDays());
			case NEEDS_INFO -> plus(today, out || urgent ? 1 : t.answerDays());
			case ACCEPTED -> plus(today, urgent ? 1 : t.scheduleDays());
			case INSURANCE_VERIFICATION -> plus(today, urgent ? 1 : 2);
			// How long many plans may take to answer: 7 calendar days, 3 when urgent
			case AUTHORIZATION_PENDING -> "DENIED".equals(r.getAuthorizationStatus()) ? plus(today, 1)
					: (r.getAuthorizationRequestedOn() == null ? today : r.getAuthorizationRequestedOn()).plusDays(urgent ? 3 : 7);
			case SCHEDULED -> plus(r.getAppointmentAt() == null ? today : r.getAppointmentAt().atZone(ZoneId.systemDefault()).toLocalDate(), 1);
			case SEEN -> plus(today, out ? t.reportDays() : 3);
			case REPORT_RECEIVED -> plus(today, 3);
			case COMPLETED, CANCELLED -> null;
		};
	}

	static LocalDate plus(LocalDate from, int businessDays) {
		LocalDate d = from;
		int left = businessDays;
		while (left > 0) {
			d = d.plusDays(1);
			if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
				left--;
			}
		}
		return d;
	}

	/** What to do next, in a few words (list, dashboard and reminder tasks). */
	public static String nextStep(Referral r) {
		if (!r.isOpen()) {
			return "Done";
		}
		boolean out = r.isOutbound();
		boolean late = r.isOverdue();
		String authorization = r.authorizationProblem();
		if (authorization != null) {
			return authorization + ("DENIED".equals(r.getAuthorizationStatus()) ? ": appeal or call the patient" : ": call the insurer");
		}
		if (r.getPrivateStep() != null) {
			return r.getPrivateStep() + (late ? " (late)" : "");
		}
		return switch (r.getStatus()) {
			case DRAFT -> "Send the referral";
			case SENT -> "LINK".equals(r.getSentHow()) ? (late ? "Link not opened yet: call the office" : "Waiting for them to open the link")
					: r.getSentHow() != null ? (late ? "No answer yet: call the office" : "Waiting for their answer")
					: late ? "No delivery report: call the office" : "Waiting for the delivery report";
			case FAX_FAILED -> "Check the number and send again";
			case DELIVERED -> late ? "No answer yet: call the office" : "Waiting for their answer";
			case ACCEPTED -> late ? "No visit date yet: call the office" : "Get the visit date";
			case NEEDS_INFO -> out ? "Send what they asked for" : "Waiting for the other office";
			case SCHEDULED -> late ? "Check if the patient was seen" : "Visit is booked";
			case SEEN -> out ? (late ? "No report yet: ask for it" : r.getReportRequestedAt() != null ? "Report asked for" : "Waiting for the report")
					: r.getReportSharedAt() == null ? "Send the report back"
					: late ? "Report not opened: call the office" : "Waiting for the office to open the report";
			case REPORT_RECEIVED -> (r.getReportReviewerName() == null ? "Doctor" : r.getReportReviewerName()) + " to review the report";
			case DECLINED -> "Send to another specialist";
			case NO_SHOW -> out ? "Contact the patient" : "Call to book a new date";
			case UNREACHABLE -> "Check the phone number";
			case RECEIVED, IN_REVIEW -> "Accept or decline";
			case INSURANCE_VERIFICATION -> r.getInsuranceStatus() != null && !"ACTIVE".equals(r.getInsuranceStatus())
					? "Coverage problem: call the patient" : "ACTIVE".equals(r.getInsuranceStatus()) ? "Coverage is active: record the authorization" : "Check the insurance";
			case AUTHORIZATION_PENDING -> late ? "No authorization yet: call the insurer" : "Waiting for authorization";
			case CONTACTING_PATIENT -> r.getCallAttempts() == 0 ? "Call the patient"
					: r.getCallAttempts() + (r.getCallAttempts() == 1 ? " call made" : " calls made")
							+ (r.getCallAttempts() >= 3 ? ": tell the referring office" : ": try again");
			case COMPLETED, CANCELLED -> "Done";
		};
	}
}
