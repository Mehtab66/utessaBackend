package com.crm.crm_backend.marketing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.application.CmsNpiRegistryClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Reads sample NPI Registry records the way the live API returns them. No internet needed. */
class CmsNpiRegistryClientTest {

	private final ObjectMapper json = new ObjectMapper();

	private static final String GROUP = """
			{"number":"1649477688","enumeration_type":"NPI-2",
			 "basic":{"organization_name":"LAKESIDE HEART GROUP SC","authorized_official_first_name":"ADA",
			   "authorized_official_last_name":"CAMPO","authorized_official_credential":"MD",
			   "authorized_official_title_or_position":"President","authorized_official_telephone_number":"7736451000",
			   "enumeration_date":"2007-07-02","last_updated":"2025-09-11","status":"A"},
			 "addresses":[
			   {"address_purpose":"MAILING","address_1":"PO BOX 22","city":"CHICAGO","state":"IL","postal_code":"606221234"},
			   {"address_purpose":"LOCATION","address_1":"1431 N WESTERN AVE","address_2":"#506","city":"CHICAGO","state":"IL",
			    "postal_code":"60622","telephone_number":"773-645-1000","fax_number":"773-645-1069"}],
			 "taxonomies":[
			   {"desc":"Internal Medicine","primary":false,"license":"036","state":"IL"},
			   {"desc":"Internal Medicine, Cardiovascular Disease","primary":true,"license":"036","state":"IL"}],
			 "other_names":[{"organization_name":"LAKESIDE CARDIOLOGY"}]}
			""";

	private static final String COUNSELOR = """
			{"number":"1111111111","enumeration_type":"NPI-1","basic":{"first_name":"SAM","last_name":"LEE"},
			 "addresses":[],"taxonomies":[{"desc":"Counselor","primary":true},{"desc":"Family Medicine","primary":false}]}
			""";

	@Test
	void readsTheFullRecordOfAPractice() throws Exception {
		NpiResult r = CmsNpiRegistryClient.map(json.readTree(GROUP));
		assertThat(r.name()).isEqualTo("Lakeside Heart Group Sc");
		assertThat(r.type()).isEqualTo("Organization");
		assertThat(r.specialty()).isEqualTo("Internal Medicine, Cardiovascular Disease");
		assertThat(r.specialties().get(0).primary()).isTrue();
		assertThat(r.specialties()).hasSize(2);
		assertThat(r.street()).isEqualTo("1431 N Western Ave");
		assertThat(r.street2()).isEqualTo("#506");
		assertThat(r.phone()).isEqualTo("773-645-1000");
		assertThat(r.fax()).isEqualTo("773-645-1069");
		assertThat(r.mailingAddress()).isEqualTo("Po Box 22, Chicago, IL, 60622-1234");
		assertThat(r.contactName()).isEqualTo("Ada Campo, MD");
		assertThat(r.contactTitle()).isEqualTo("President");
		assertThat(r.contactPhone()).isEqualTo("773-645-1000");
		assertThat(r.otherNames()).containsExactly("Lakeside Cardiology");
		assertThat(r.enumerationDate()).isEqualTo("2007-07-02");
		assertThat(r.status()).isEqualTo("Active");
	}

	@Test
	void givesACompanyFormTheExactNameAndTheMailingAddressInParts() throws Exception {
		var c = CmsNpiRegistryClient.map(json.readTree(GROUP.replace("\"primary\":true,", "\"primary\":true,\"code\":\"207RC0000X\","))).company();
		assertThat(c.legalName()).isEqualTo("LAKESIDE HEART GROUP SC");
		assertThat(c.taxonomyCode()).isEqualTo("207RC0000X");
		assertThat(List.of(c.street(), c.city(), c.state(), c.zip())).containsExactly("PO Box 22", "Chicago", "IL", "60622-1234");
		assertThat(c.suite()).isNull();
		assertThat(c.phone()).isNull();
		assertThat(CmsNpiRegistryClient.map(json.readTree(COUNSELOR)).company()).isNull();
		var abroad = CmsNpiRegistryClient.map(json.readTree(GROUP.replace("\"MAILING\",", "\"MAILING\",\"country_code\":\"CA\","))).company();
		assertThat(abroad.legalName()).isEqualTo("LAKESIDE HEART GROUP SC");
		assertThat(abroad.street()).isNull();
		assertThat(CmsNpiRegistryClient.map(json.readTree(GROUP.replace("1431 N WESTERN AVE", "200 1ST ST SW"))).street()).isEqualTo("200 1st St SW");
	}

	@Test
	void givesAProviderFormTheNameInParts() throws Exception {
		var p = CmsNpiRegistryClient.map(json.readTree(COUNSELOR.replace("\"SAM\"", "\"MARY ANN\"").replace("\"LEE\"", "\"O'NEIL-SMITH\",\"middle_name\":\"C\""))).person();
		assertThat(List.of(p.firstName(), p.middleName(), p.lastName())).containsExactly("Mary Ann", "C", "O'Neil-Smith");
		assertThat(CmsNpiRegistryClient.map(json.readTree(COUNSELOR)).person().middleName()).isNull();
		assertThat(CmsNpiRegistryClient.map(json.readTree(GROUP)).person()).isNull();
	}

	@Test
	void keepsOnlyProvidersWhoseMainSpecialtyIsTheTypeAskedFor() throws Exception {
		JsonNode group = json.readTree(GROUP);
		JsonNode counselor = json.readTree(COUNSELOR);
		assertThat(CmsNpiRegistryClient.mainSpecialtyMatches(group, "cardiovascular disease")).isTrue();
		assertThat(CmsNpiRegistryClient.mainSpecialtyMatches(counselor, "family medicine")).isFalse();
		assertThat(CmsNpiRegistryClient.mainSpecialtyMatches(counselor, "counselor")).isTrue();
	}
}
