package com.crm.crm_backend.tools.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.shared.exception.ApiException;

class DocumentReaderParseTest {

	@Test
	void readsTheAnswerAndDropsBadValues() {
		DocumentReaderService.Reading r = DocumentReaderService.parse("""
				```json
				{"docType":"Claim denial","title":"Denial for Jane Doe","summary":"The claim was denied.",
				 "facts":[{"label":"Claim number","value":"C-1"},{"label":"","value":"x"}],
				 "dates":[{"label":"Appeal deadline","date":"2027-01-10"},{"label":"Bad","date":"soon"}],
				 "actions":[{"title":"File an appeal","dueDate":"2027-01-05","why":"Deadline"},{"title":"Call payer","dueDate":null}],
				 "warnings":["Appeal due in 27 days"],"answer":null,"containsPatientInfo":true}
				```""");
		assertThat(r.docType()).isEqualTo("Claim denial");
		assertThat(r.facts()).hasSize(1);
		assertThat(r.dates()).containsExactly(new DocumentReaderService.KeyDate("Appeal deadline", LocalDate.of(2027, 1, 10)));
		assertThat(r.actions()).hasSize(2);
		assertThat(r.actions().get(1).dueDate()).isNull();
		assertThat(r.answer()).isNull();
		assertThatThrownBy(() -> DocumentReaderService.parse("no json")).isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> DocumentReaderService.parse("{\"summary\":\"\"}")).isInstanceOf(ApiException.class);
	}

	@Test
	void knowsFileTypesByTheirFirstBytes() {
		assertThat(DocumentReaderService.sniff("%PDF-1.7 rest".getBytes())).isEqualTo("application/pdf");
		assertThat(DocumentReaderService.sniff(new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00, 0x00 })).isEqualTo("image/jpeg");
		assertThat(DocumentReaderService.sniff(new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00 })).isEqualTo("image/png");
		assertThat(DocumentReaderService.sniff("MZ executable".getBytes())).isNull();
	}
}
