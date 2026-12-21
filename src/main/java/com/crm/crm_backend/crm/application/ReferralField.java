package com.crm.crm_backend.crm.application;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.domain.Referral;

/** The details both offices share. A correction after sending updates only the ones that changed. */
public enum ReferralField {

	SERVICE("Service", Referral::getServiceRequested, (f, t) -> t.setServiceRequested(f.getServiceRequested())),
	REASON("Reason", Referral::getReason, (f, t) -> t.setReason(f.getReason())),
	DIAGNOSIS("Diagnosis", Referral::getDiagnosisCodes, (f, t) -> t.setDiagnosisCodes(f.getDiagnosisCodes())),
	PRIORITY("Priority", r -> word(r.getPriority()), (f, t) -> t.setPriority(f.getPriority())),
	DOCTOR("Referring doctor", Referral::getReferringProviderName, (f, t) -> t.setReferringProviderName(f.getReferringProviderName())),
	DOCTOR_NPI("Referring doctor NPI", Referral::getReferringProviderNpi, (f, t) -> t.setReferringProviderNpi(f.getReferringProviderNpi())),
	REFERRED_TO("Referred to", Referral::getReferredToProvider, (f, t) -> t.setReferredToProvider(f.getReferredToProvider())),
	INSURANCE("Insurance", Referral::getInsurancePayer, (f, t) -> t.setInsurancePayer(f.getInsurancePayer())),
	MEMBER_ID("Member ID", Referral::getMemberId, (f, t) -> t.setMemberId(f.getMemberId())),
	AUTHORIZATION("Authorization number", Referral::getAuthorizationNumber, (f, t) -> t.setAuthorizationNumber(f.getAuthorizationNumber())),
	AUTHORIZATION_END("Authorization ends", r -> r.getAuthorizationExpiresOn() == null ? null : r.getAuthorizationExpiresOn().toString(),
			(f, t) -> t.setAuthorizationExpiresOn(f.getAuthorizationExpiresOn()));

	public record Change(ReferralField field, String before, String after) {
	}

	private final String label;
	private final Function<Referral, String> value;
	private final BiConsumer<Referral, Referral> copy;

	ReferralField(String label, Function<Referral, String> value, BiConsumer<Referral, Referral> copy) {
		this.label = label;
		this.value = value;
		this.copy = copy;
	}

	String label() {
		return label;
	}

	void copy(Referral from, Referral to) {
		copy.accept(from, to);
	}

	static Map<ReferralField, String> values(Referral r) {
		Map<ReferralField, String> all = new EnumMap<>(ReferralField.class);
		for (ReferralField f : values()) {
			all.put(f, f.value.apply(r));
		}
		return all;
	}

	static List<Change> changes(Map<ReferralField, String> before, Referral now) {
		List<Change> list = new ArrayList<>();
		for (ReferralField f : values()) {
			String after = f.value.apply(now);
			if (!Objects.equals(before.get(f), after)) {
				list.add(new Change(f, before.get(f), after));
			}
		}
		return list;
	}

	private static String word(Priority p) {
		return p == null ? null : CrmSupport.humanize(p);
	}
}
