package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.marketing.api.dto.MktDtos.CheckRow;
import com.crm.crm_backend.marketing.api.dto.MktDtos.FollowUpBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.IssuesResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.RequestResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReviewRequestBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReviewRow;
import com.crm.crm_backend.marketing.api.dto.MktDtos.ReviewSummary;
import com.crm.crm_backend.marketing.application.ContentCheck.Issue;
import com.crm.crm_backend.marketing.domain.MktReviewRequest;
import com.crm.crm_backend.marketing.domain.MktSend;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.infrastructure.MktReviewRequestRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Review requests without review gating: every patient asked gets the same public review link.
 * The private star rating only decides whether staff should follow up.
 */
@Service
public class ReviewService {

	public static final String SMS_TEXT = "Hi {{firstName}}, thank you for choosing {{practiceName}}. How did we do? {{reviewLink}}";
	public static final String EMAIL_SUBJECT = "How did we do?";
	public static final String EMAIL_TEXT = """
			Hi {{firstName}},

			Thank you for choosing {{practiceName}}. We would love to hear how we did. It takes less than a minute:

			{{reviewLink}}

			Thank you!
			{{practiceName}}""";

	private static final int REPEAT_DAYS = 90;

	private static final List<String> REVEALING = List.of("your visit", "your appointment", "your treatment", "your procedure",
			"your condition", "your diagnosis", "your surgery", "your medication", "your results", "your test", "your chart",
			"your records", "our records", "your insurance", "your bill", "your doctor", "your provider", "your care",
			"your therapist", "we treated", "we saw you", "when you came in", "during your", "as your", "your session",
			"your prescription", "your exam");

	private final MktReviewRequestRepository reviews;
	private final PatientRepository patients;
	private final ConsentService consent;
	private final Dispatcher dispatcher;
	private final MktLinks links;
	private final MktSupport support;

	public ReviewService(MktReviewRequestRepository reviews, PatientRepository patients, ConsentService consent,
			Dispatcher dispatcher, MktLinks links, MktSupport support) {
		this.reviews = reviews;
		this.patients = patients;
		this.consent = consent;
		this.dispatcher = dispatcher;
		this.links = links;
		this.support = support;
	}

	@Transactional(readOnly = true)
	public ReviewSummary summary(UserPrincipal p) {
		support.require(p, MktSupport.REVIEWS);
		UUID org = support.orgId();
		List<MktReviewRequest> all = reviews.findByOrganizationIdOrderByCreatedAtDesc(org);
		Map<UUID, Patient> people = ConsentService.byId(patients.findByOrganizationIdAndIdIn(org,
				all.stream().map(MktReviewRequest::getPatientId).distinct().toList()));
		List<ReviewRow> rows = all.stream().limit(1000).map(r -> {
			Patient x = people.get(r.getPatientId());
			return new ReviewRow(r.getId(), r.getPatientId(), x == null ? "Removed record" : x.getFullName(), r.getChannel(),
					r.getStatus(), r.getSkipReason(), r.getRating(), r.getFeedback(), r.getRatedAt(), r.getClickedReviewAt(),
					r.getFollowUp(), r.getFollowUpNote(), r.getCreatedByName(), r.getCreatedAt());
		}).toList();
		long sent = all.stream().filter(r -> "SENT".equals(r.getStatus()) || "QUEUED".equals(r.getStatus())).count();
		List<Integer> ratings = all.stream().map(MktReviewRequest::getRating).filter(x -> x != null).toList();
		Double avg = ratings.isEmpty() ? null : Math.round(ratings.stream().mapToInt(i -> i).average().orElse(0) * 10) / 10.0;
		return new ReviewSummary(all.size(), sent, ratings.size(), avg,
				all.stream().filter(r -> r.getClickedReviewAt() != null).count(),
				all.stream().filter(r -> "OPEN".equals(r.getFollowUp())).count(), rows);
	}

	@Transactional
	public RequestResult request(UserPrincipal p, ReviewRequestBody body) {
		support.require(p, MktSupport.REVIEWS);
		UUID org = support.orgId();
		if (body.patientIds() == null || body.patientIds().isEmpty()) {
			throw ApiException.badRequest("Choose at least one patient.");
		}
		if (body.patientIds().size() > 200) {
			throw ApiException.badRequest("Ask up to 200 patients at a time.");
		}
		String channel = MktSupport.oneOf(body.channel(), "Channel", "SMS", "EMAIL");
		MktSettings s = support.settings(org);
		requireReady(s, channel);
		List<Patient> people = patients.findByOrganizationIdAndIdIn(org, new HashSet<>(body.patientIds()));
		ConsentService.Gate gate = consent.gate(org, people.stream().map(Patient::getId).toList());
		String practice = dispatcher.practiceName(org, s);
		List<CheckRow> rows = new ArrayList<>();
		long sent = 0;
		for (Patient x : people) {
			MktReviewRequest r = ask(org, gate, x, channel, null, s, practice, p);
			boolean ok = !"SKIPPED".equals(r.getStatus()) && !"FAILED".equals(r.getStatus());
			sent += ok ? 1 : 0;
			rows.add(new CheckRow(x.getId(), x.getFullName(), r.getStatus(), r.getSkipReason()));
		}
		support.audit(org, p, "REVIEWS_REQUESTED", "REVIEW", null, null, sent + " sent, " + (people.size() - sent) + " skipped");
		return new RequestResult(sent, people.size() - sent, rows);
	}

	void requireReady(MktSettings s, String channel) {
		if (MktSupport.clean(s.getReviewUrl()) == null) {
			throw ApiException.badRequest("Add your public review link (for example your Google review page) in Marketing settings first.");
		}
		List<String> blockers = dispatcher.blockers(s, channel);
		if (!blockers.isEmpty()) {
			throw ApiException.badRequest(blockers.get(0));
		}
	}

	/** Creates one review request and sends it (or records why not). */
	MktReviewRequest ask(UUID org, ConsentService.Gate gate, Patient x, String channel, UUID appointmentId, MktSettings s,
			String practice, UserPrincipal actor) {
		MktReviewRequest r = new MktReviewRequest();
		r.setOrganizationId(org);
		r.setPatientId(x.getId());
		r.setAppointmentId(appointmentId);
		r.setChannel(channel);
		r.setToken(MktSupport.token());
		r.setCreatedBy(actor == null ? null : actor.userId());
		r.setCreatedByName(actor == null ? "Automation" : support.actorName(actor));
		boolean recent = !reviews.findByOrganizationIdAndPatientIdAndCreatedAtAfter(org, x.getId(),
				Instant.now().minus(REPEAT_DAYS, ChronoUnit.DAYS)).stream().filter(o -> !"SKIPPED".equals(o.getStatus())).toList().isEmpty();
		if (recent) {
			r.setStatus("SKIPPED");
			r.setSkipReason("Already asked in the last " + REPEAT_DAYS + " days");
			return reviews.save(r);
		}
		if (x.getLifecycleStage() == com.crm.crm_backend.crm.domain.Lifecycle.LEAD) {
			r.setStatus("SKIPPED");
			r.setSkipReason("Still a lead, not a patient");
			return reviews.save(r);
		}
		r.setStatus("PENDING");
		r = reviews.save(r);
		boolean sms = "SMS".equals(channel);
		Dispatcher.Message m = new Dispatcher.Message("REVIEW", r.getId(), channel, "CARE", sms ? null : EMAIL_SUBJECT,
				sms ? SMS_TEXT : EMAIL_TEXT, actor == null ? null : actor.userId());
		MktSend send = dispatcher.dispatch(org, gate, x, m, s, null, links.review(r.getToken()), practice, Instant.now());
		r.setSendId(send.getId());
		r.setStatus("DEFERRED".equals(send.getStatus()) ? "QUEUED" : send.getStatus());
		r.setSkipReason(MktSupport.truncate(send.getSkipReason() != null ? send.getSkipReason() : send.getError(), 250));
		return reviews.save(r);
	}

	@Transactional
	public ReviewRow followUp(UserPrincipal p, UUID id, FollowUpBody body) {
		support.require(p, MktSupport.REVIEWS);
		UUID org = support.orgId();
		MktReviewRequest r = reviews.findByIdAndOrganizationId(id, org).orElseThrow(() -> ApiException.notFound("Review request not found."));
		r.setFollowUp(MktSupport.oneOf(body.status(), "Follow-up", "NONE", "OPEN", "DONE"));
		r.setFollowUpNote(MktSupport.truncate(MktSupport.clean(body.note()), 2000));
		reviews.save(r);
		support.audit(org, p, "REVIEW_FOLLOW_UP", "REVIEW", r.getId(), r.getPatientId(), r.getFollowUp());
		Patient x = patients.findById(r.getPatientId()).orElse(null);
		return new ReviewRow(r.getId(), r.getPatientId(), x == null ? "Removed record" : x.getFullName(), r.getChannel(),
				r.getStatus(), r.getSkipReason(), r.getRating(), r.getFeedback(), r.getRatedAt(), r.getClickedReviewAt(),
				r.getFollowUp(), r.getFollowUpNote(), r.getCreatedByName(), r.getCreatedAt());
	}

	/** Checks a public reply to an online review: it must not confirm the reviewer is a patient. */
	public IssuesResult replyCheck(UserPrincipal p, String text) {
		support.require(p, MktSupport.REVIEWS);
		List<Issue> out = new ArrayList<>();
		if (text == null || text.isBlank()) {
			out.add(new Issue("ERROR", "Write the reply first."));
			return new IssuesResult(out);
		}
		String lower = text.toLowerCase(Locale.ROOT);
		List<String> hits = REVEALING.stream().filter(lower::contains).toList();
		if (!hits.isEmpty()) {
			out.add(new Issue("ERROR", "This confirms the reviewer is a patient (" + String.join(", ", hits)
					+ "). HIPAA does not allow that in a public reply, even if they said it first."));
		}
		List<String> health = ContentCheck.check("EMAIL", "CARE", "x", text, false).stream()
				.filter(i -> i.message().startsWith("This may reveal")).map(Issue::message).toList();
		health.forEach(h -> out.add(new Issue("ERROR", h)));
		if (out.isEmpty()) {
			out.add(new Issue("OK", "Looks safe: it does not confirm this person is a patient or share health details."));
		}
		out.add(new Issue("TIP", "A safe pattern: thank them, say you take all feedback seriously, and invite them to call the office to talk privately."));
		return new IssuesResult(out);
	}
}
