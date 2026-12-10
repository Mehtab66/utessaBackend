package com.crm.crm_backend.marketing.application;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.marketing.api.dto.MktDtos.PrefsBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PrefsView;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PublicRatingBody;
import com.crm.crm_backend.marketing.api.dto.MktDtos.PublicReview;
import com.crm.crm_backend.marketing.domain.MktReviewRequest;
import com.crm.crm_backend.marketing.domain.MktSend;
import com.crm.crm_backend.marketing.domain.MktSettings;
import com.crm.crm_backend.marketing.domain.MktSuppression;
import com.crm.crm_backend.marketing.infrastructure.MktReviewRequestRepository;
import com.crm.crm_backend.marketing.infrastructure.MktSendRepository;
import com.crm.crm_backend.marketing.infrastructure.MktSuppressionRepository;
import com.crm.crm_backend.shared.exception.ApiException;

/**
 * Pages patients reach from a link, without signing in: email preferences / unsubscribe and the
 * review page. The secret token in the link is the only key; pages show no health details.
 */
@Service
public class PublicService {

	private final MktSendRepository sends;
	private final MktSuppressionRepository suppressions;
	private final MktReviewRequestRepository reviews;
	private final ConsentService consent;
	private final Dispatcher dispatcher;
	private final MktSupport support;

	public PublicService(MktSendRepository sends, MktSuppressionRepository suppressions, MktReviewRequestRepository reviews,
			ConsentService consent, Dispatcher dispatcher, MktSupport support) {
		this.sends = sends;
		this.suppressions = suppressions;
		this.reviews = reviews;
		this.consent = consent;
		this.dispatcher = dispatcher;
		this.support = support;
	}

	/* ── Email preferences ──────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public PrefsView prefs(String token) {
		MktSend s = send(token);
		return prefsView(s);
	}

	private PrefsView prefsView(MktSend s) {
		UUID org = s.getOrganizationId();
		MktSettings settings = support.settings(org);
		MktSuppression sup = s.getContact() == null ? null
				: suppressions.findByOrganizationIdAndChannelAndContact(org, s.getChannel(), s.getContact()).orElse(null);
		boolean all = sup == null || !"ALL".equals(sup.getScope());
		boolean marketing = sup == null;
		return new PrefsView(dispatcher.practiceName(org, settings), s.getChannel(), ConsentService.mask(s.getContact()),
				settings.addressLine(), marketing, all);
	}

	/** choice: MARKETING (stop marketing only), ALL (stop every email), RESUBSCRIBE. */
	@Transactional
	public PrefsView choose(String token, PrefsBody body) {
		MktSend s = send(token);
		UUID org = s.getOrganizationId();
		String choice = MktSupport.oneOf(body == null ? null : body.choice(), "Choice", "MARKETING", "ALL", "RESUBSCRIBE");
		if (s.getContact() == null) {
			throw ApiException.badRequest("This link has no address attached.");
		}
		String ch = s.getChannel();
		String what = "SMS".equals(ch) ? "texts" : "emails";
		switch (choice) {
			case "MARKETING" -> {
				consent.suppress(org, null, ch, s.getContact(), "MARKETING", "Stopped marketing " + what + " on the preferences page", "EMAIL_LINK", s.getPatientId());
				consent.revokeFor(org, ch, s.getContact(), Set.of("MARKETING"), "EMAIL_LINK", "Used the unsubscribe link");
			}
			case "ALL" -> {
				consent.suppress(org, null, ch, s.getContact(), "ALL", "Stopped all " + what + " on the preferences page", "EMAIL_LINK", s.getPatientId());
				consent.revokeFor(org, ch, s.getContact(), Set.of("MARKETING", "CARE"), "EMAIL_LINK", "Used the unsubscribe link");
			}
			default -> {
				MktSuppression sup = suppressions.findByOrganizationIdAndChannelAndContact(org, ch, s.getContact()).orElse(null);
				if (sup != null && !"EMAIL_LINK".equals(sup.getSource()) && !"SMS_KEYWORD".equals(sup.getSource())) {
					throw ApiException.conflict("Please contact the practice to start getting " + what + " again.");
				}
				consent.unsuppress(org, ch, s.getContact(), "Patient resubscribed by link");
				consent.grantFor(org, ch, s.getContact(), "CARE", "EMAIL_LINK", "Chose to get " + what + " again on the preferences page",
						"Preferences link, " + Instant.now());
			}
		}
		return prefsView(s);
	}

	/** One-click unsubscribe from the email program's own button (RFC 8058). */
	@Transactional
	public void oneClick(String token) {
		MktSend s = send(token);
		if (s.getContact() == null) {
			return;
		}
		boolean marketing = "MARKETING".equals(s.getPurpose());
		consent.suppress(s.getOrganizationId(), null, s.getChannel(), s.getContact(), marketing ? "MARKETING" : "ALL",
				"One-click unsubscribe", "EMAIL_LINK", s.getPatientId());
		consent.revokeFor(s.getOrganizationId(), s.getChannel(), s.getContact(),
				marketing ? Set.of("MARKETING") : Set.of("MARKETING", "CARE"), "EMAIL_LINK", "One-click unsubscribe");
	}

	private MktSend send(String token) {
		if (token == null || token.length() < 20) {
			throw ApiException.notFound("This link is not valid.");
		}
		return sends.findByToken(token).orElseThrow(() -> ApiException.notFound("This link is not valid."));
	}

	/* ── Review page ────────────────────────────────────────────────── */

	@Transactional(readOnly = true)
	public PublicReview review(String token) {
		MktReviewRequest r = reviewRequest(token);
		MktSettings s = support.settings(r.getOrganizationId());
		return new PublicReview(dispatcher.practiceName(r.getOrganizationId(), s), r.getRating() != null, r.getRating(),
				MktSupport.clean(s.getReviewUrl()));
	}

	/**
	 * Saves the private rating. Everyone then sees the public review link, whatever they rated
	 * (no review gating). Low ratings open a follow-up for staff.
	 */
	@Transactional
	public PublicReview rate(String token, PublicRatingBody body) {
		MktReviewRequest r = reviewRequest(token);
		Integer rating = body == null ? null : body.rating();
		if (rating == null || rating < 1 || rating > 5) {
			throw ApiException.badRequest("Choose 1 to 5 stars.");
		}
		r.setRating(rating);
		r.setFeedback(MktSupport.truncate(MktSupport.clean(body.feedback()), 2000));
		r.setRatedAt(Instant.now());
		if (rating <= 3 && "NONE".equals(r.getFollowUp())) {
			r.setFollowUp("OPEN");
		}
		reviews.save(r);
		support.auditSystem(r.getOrganizationId(), "REVIEW_RATED", "REVIEW", r.getId(), r.getPatientId(), rating + " stars");
		return review(token);
	}

	@Transactional
	public void reviewClicked(String token) {
		MktReviewRequest r = reviewRequest(token);
		if (r.getClickedReviewAt() == null) {
			r.setClickedReviewAt(Instant.now());
			reviews.save(r);
		}
	}

	private MktReviewRequest reviewRequest(String token) {
		if (token == null || token.length() < 20) {
			throw ApiException.notFound("This link is not valid.");
		}
		return reviews.findByToken(token).orElseThrow(() -> ApiException.notFound("This link is not valid."));
	}
}
