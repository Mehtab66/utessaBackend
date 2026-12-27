package com.crm.crm_backend.operations.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.operations.application.PayerMatch.Match;
import com.crm.crm_backend.operations.application.PayerMatch.PayerRef;

/** Only a clear name matches by itself. Everything else waits for a person. */
class PayerMatchTest {

	private static PayerRef payer(String name, String shortName, String type) {
		return new PayerRef(UUID.randomUUID(), name, shortName, type);
	}

	private static final List<PayerRef> PAYERS = List.of(
			payer("Medicare Part B", "Medicare", "Medicare"), payer("State Medicaid", "Medicaid", "Medicaid"),
			payer("Blue Cross Blue Shield", "BCBS", "Commercial"), payer("Aetna", "Aetna", "Commercial"), payer("UnitedHealthcare", "UHC", "Commercial"),
			payer("Cigna Healthcare", "Cigna", "Commercial"), payer("Humana (incl. Medicare Advantage)", "Humana", "Medicare Advantage"),
			payer("Wellcare Medicare Advantage", "Wellcare", "Medicare Advantage"), payer("Medicaid managed care plan", "Medicaid MCO", "Medicaid managed care"),
			payer("Molina Healthcare", "Molina", "Medicaid managed care"), payer("TRICARE", "TRICARE", "Military"), payer("Ambetter (Marketplace)", "Ambetter", "Marketplace"));

	private static Match match(String name) {
		return PayerMatch.match(name, PAYERS, Map.of());
	}

	private static String found(String name) {
		Match m = match(name);
		return m.payer() == null ? null : m.payer().shortName();
	}

	private static String suggested(String name) {
		Match m = match(name);
		assertThat(m.payer()).as(name).isNull();
		return m.suggestion() == null ? null : m.suggestion().shortName();
	}

	@Test
	void theSameNameMatchesByItself() {
		assertThat(found("aetna")).isEqualTo("Aetna");
		assertThat(found(" United Healthcare ")).isEqualTo("UHC");
		assertThat(found("Cigna")).isEqualTo("Cigna");
		assertThat(found("bcbs")).isEqualTo("BCBS");
		assertThat(found("Tricare")).isEqualTo("TRICARE");
		assertThat(found("Medicare")).isEqualTo("Medicare");
		assertThat(found("Medicaid")).isEqualTo("Medicaid");
	}

	@Test
	void aSimilarNameIsOnlySuggested() {
		assertThat(suggested("atena")).isEqualTo("Aetna");
		assertThat(suggested("Aetna Choice POS II")).isEqualTo("Aetna");
		assertThat(suggested("Molina of Texas")).isEqualTo("Molina");
		// Our record is Medicare Advantage, and the patient may have another Humana plan
		assertThat(suggested("Humana")).isEqualTo("Humana");
		assertThat(suggested("Ambetter")).isEqualTo("Ambetter");
	}

	@Test
	void anotherKindOfPlanIsNeverTheSamePayer() {
		assertThat(suggested("Aetna Medicare Advantage")).isNull();
		assertThat(suggested("Medicare Advantage")).isNull();
		assertThat(suggested("UnitedHealthcare Medicaid")).isNull();
		assertThat(suggested("Oscar Health")).isNull();
		assertThat(suggested("abc")).isNull();
		assertThat(suggested("Other")).isNull();
	}

	@Test
	void aPersonDecides() {
		UUID aetna = PAYERS.get(3).id();
		assertThat(PayerMatch.match("ATENA", PAYERS, Map.of("atena", Optional.of(aetna))).payer().shortName()).isEqualTo("Aetna");
		assertThat(PayerMatch.match("Oscar Health", PAYERS, Map.of("oscarhealth", Optional.empty())).notOurs()).isTrue();
		// The chosen payer is no longer active: ask again
		assertThat(PayerMatch.match("Oscar Health", PAYERS, Map.of("oscarhealth", Optional.of(UUID.randomUUID()))).payer()).isNull();
	}

	@Test
	void plans() {
		assertThat(PayerMatch.covers(PayerMatch.lines("Commercial"), PayerMatch.lines("Aetna Medicare"))).isFalse();
		assertThat(PayerMatch.covers(PayerMatch.lines("Medicare Advantage"), PayerMatch.lines("Humana Medicare"))).isTrue();
		assertThat(PayerMatch.covers(PayerMatch.lines("Medicare"), PayerMatch.lines("Medicare Advantage"))).isFalse();
		assertThat(PayerMatch.covers(PayerMatch.lines("Commercial"), PayerMatch.lines("Gold 80"))).isTrue();
		assertThat(PayerMatch.networks("Aetna Choice POS II")).containsExactly("POS");
		assertThat(PayerMatch.person("Dr.  Ann  Lee, NP")).isEqualTo("ann lee");
		assertThat(PayerMatch.noInsurance("Self-pay")).isTrue();
	}
}
