package com.crm.crm_backend.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lowagie.text.pdf.AcroFields;
import com.lowagie.text.pdf.PdfReader;

import jakarta.servlet.http.Cookie;

/** Filling the CMS-855I, its papers, sending, following up and the copy sheet. */
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.file-encryption-key=test-only-file-encryption-key-0123456789")
class PayerFormsIntegrationTest extends BillingIntegrationTestBase {

	private static final String OPS = "/api/v1/operations/";
	private static final LocalDate TODAY = LocalDate.now();

	@Autowired
	MockMvc mvc;
	@Autowired
	ObjectMapper json;
	@Autowired
	StaffMemberRepository staff;
	@Autowired
	org.springframework.jdbc.core.JdbcTemplate jdbc;

	UUID org;
	Cookie owner;
	StaffMember provider;
	String group;

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		StaffMember m = new StaffMember();
		m.setOrganizationId(org);
		m.setFirstName("Dana");
		m.setMiddleName("Lou");
		m.setLastName("Reed");
		m.setJobTitle("Physician");
		m.setCategory("Provider");
		m.setProvider(true);
		m.setStatus(EmploymentStatus.ACTIVE);
		m.setSpecialty("Cardiology");
		m.setDateOfBirth(LocalDate.of(1980, 3, 4));
		m.setNpi("1234567893");
		m.setLicenseNumber("ME1");
		m.setLicenseState("TX");
		m.setDeaNumber("BR1234567");
		m.setEmail("dana@example.com");
		provider = TenantContext.callAs(org, () -> staff.saveAndFlush(m));
		group = call(post(OPS + "groups"), "{\"name\":\"Bay Heart LLC\",\"vals\":{\"taxId\":\"12-3456789\",\"npi\":\"1588203947\",\"contactName\":\"Kim Van Dyke\",\"contactPhone\":\"8135550100\",\"street\":\"1 Main St\",\"city\":\"Austin\",\"state\":\"TX\",\"zip\":\"78701\"}}", 201).get("id").asText();
	}

	private JsonNode call(MockHttpServletRequestBuilder request, Object body, int status) throws Exception {
		return call(owner, request, body, status);
	}

	private JsonNode call(Cookie who, MockHttpServletRequestBuilder request, Object body, int status) throws Exception {
		if (body != null) {
			request.contentType(MediaType.APPLICATION_JSON).content(body instanceof String s ? s : json.writeValueAsString(body));
		}
		var res = mvc.perform(request.cookie(who)).andReturn().getResponse();
		String text = res.getContentAsString(StandardCharsets.UTF_8);
		assertThat(res.getStatus()).as(text).isEqualTo(status);
		return text.isEmpty() ? null : json.readTree(text);
	}

	private String enroll(String payer, String groupId) throws Exception {
		String id = null;
		for (JsonNode p : call(get(OPS + "payers"), null, 200)) {
			id = payer.equals(p.get("shortName").asText()) ? p.get("id").asText() : id;
		}
		return call(post(OPS + "enrollments"), "{\"staffId\":\"" + provider.getId() + "\",\"payerId\":\"" + id + "\",\"status\":\"Not started\"" + (groupId == null ? "" : ",\"groupId\":\"" + groupId + "\"") + "}", 201)
				.get(0).get("id").asText();
	}

	private JsonNode enrollment(String id) throws Exception {
		for (JsonNode e : call(get(OPS + "enrollments"), null, 200)) {
			if (id.equals(e.get("id").asText())) {
				return e;
			}
		}
		throw new AssertionError(id);
	}

	private byte[] bytes(String url) throws Exception {
		var res = mvc.perform(get(url).cookie(owner)).andReturn().getResponse();
		assertThat(res.getStatus()).as(url).isEqualTo(200);
		return res.getContentAsByteArray();
	}

	private static List<String> texts(JsonNode list) {
		List<String> out = new ArrayList<>();
		list.forEach(x -> out.add(x.asText()));
		return out;
	}

	private void complete() throws Exception {
		String file = OPS + "application/" + provider.getId();
		call(put(file + "/details"), Map.of("licenseIssued", "2010-06-01", "licenseCompact", "No", "deaIssued", "2011-02-03", "deaState", "TX", "suffix", "M.D.", "newPatients", "Yes"), 200);
		String tab = null;
		for (JsonNode t : call(get(file), null, 200).get("records")) {
			tab = "edoc".equals(t.get("code").asText()) ? t.get("tabId").asText() : tab;
		}
		call(post(file + "/records"), "{\"tabId\":\"" + tab + "\",\"vals\":{\"degree\":\"MD\",\"school\":\"University of Texas\",\"grad\":\"2008-05-20\"}}", 200);
		String place = call(post(OPS + "locations"), "{\"name\":\"Main office\",\"groupId\":\"" + group + "\",\"vals\":{\"street\":\"1 Main St\",\"suite\":\"200\",\"city\":\"Austin\",\"state\":\"TX\",\"zip\":\"78701\",\"phone\":\"5125550100\"}}", 201).get("id").asText();
		call(put(file + "/locations"), "{\"ids\":[\"" + place + "\"]}", 200);
	}

	private static Map<String, Object> choices(String reason, String practice, String specialty) {
		return Map.of("reason", reason, "practice", practice, "specialty", specialty, "mailTo", "OFFICE", "startsOn", TODAY.plusDays(10).toString(), "official", "Pat Van Horn");
	}

	@Test
	void listsMissingAnswersFirstAndSuggestsTheChoices() throws Exception {
		String e = enroll("Medicare", null);
		JsonNode p = call(post(OPS + "enrollments/" + e + "/forms/CMS-855I/preview"), null, 200);
		assertThat(p.get("choices").get("specialty").asText()).isEqualTo("Cardiovascular Disease (Cardiology)");
		assertThat(p.get("choices").get("reason").asText()).isEqualTo("NEW");
		assertThat(texts(p.get("missing"))).contains("Professional school", "Date the license started", "Group. Choose it on the payer application", "Mailing address");
		assertThat(p.get("byHand").toString()).contains("Social Security number", "Section 3", "Section 15B");
		assertThat(p.get("form").get("checkDue").asBoolean()).isTrue();
		assertThat(call(post(OPS + "forms/CMS-855I/checked"), null, 200).get("checkDue").asBoolean()).isFalse();
		// Only Medicare uses this form
		call(post(OPS + "enrollments/" + enroll("Aetna", null) + "/forms/CMS-855I/preview"), null, 400);
	}

	@Test
	void fillsTheRealFormAndKeepsItWithTheDocuments() throws Exception {
		complete();
		String e = enroll("Medicare", group);
		String url = OPS + "enrollments/" + e + "/forms/CMS-855I";
		assertThat(texts(call(post(url + "/preview"), choices("NEW", "GROUP_ONLY", "Cardiovascular Disease (Cardiology)"), 200).get("missing"))).isEmpty();
		JsonNode f = call(post(url), choices("NEW", "GROUP_ONLY", "Cardiovascular Disease (Cardiology)"), 201);
		assertThat(f.get("docType").asText()).isEqualTo("CMS-855I");
		byte[] pdf = bytes(OPS + "files/" + f.get("id").asText() + "/content");
		Files.write(Path.of("target", "cms855i-filled.pdf"), pdf);
		PdfReader r = new PdfReader(pdf);
		assertThat(r.getNumberOfPages()).isEqualTo(26);
		AcroFields b = r.getAcroFields();
		Map<String, String> want = Map.ofEntries(Map.entry("CheckBox1", "On"), Map.entry("5-1", "Dana"), Map.entry("5-2", "L"), Map.entry("5-3", "Reed"), Map.entry("5-4", "M.D."),
				Map.entry("5-11", "03/04/1980"), Map.entry("5-13", "1234567893"), Map.entry("5-14", "University of Texas"), Map.entry("5-15", "2008"), Map.entry("CheckBox5-4", "Active License"),
				Map.entry("5-16", "ME1"), Map.entry("5-17", "06/01/2010"), Map.entry("5-18", "TX"), Map.entry("CheckBox5-10", "No"), Map.entry("CheckBox5-7", "Not Applicable"), Map.entry("5-23", "BR1234567"),
				Map.entry("CheckBox5-11", "Yes"), Map.entry("6-3", "1 Main St"), Map.entry("6-4", "200"), Map.entry("7-8", "P"), Map.entry("CheckBox11-1", "No Private Practice/Reassign All"), Map.entry("16-4", "Reed"), Map.entry("16-8", "pending"), Map.entry("16-9", "1234567893"), Map.entry("CheckBox16-1-2", "Add"),
				Map.entry("CheckBox16-2-2", "Add"), Map.entry("16-11", "Bay Heart LLC"), Map.entry("16-12", "12-3456789"), Map.entry("16-13", "pending"), Map.entry("16-14", "1588203947"),
				Map.entry("17-3", "Main office"), Map.entry("21-2", "Kim"), Map.entry("21-4", "Van Dyke"), Map.entry("24-7", "Pat"), Map.entry("24-9", "Van Horn"));
		want.forEach((k, v) -> assertThat(b.getField(k)).as(k).isEqualTo(v));
		// Only the provider states these
		for (String k : List.of("5-10", "16-6", "24-6", "24-11", "CheckBox10-1", "CheckBox10-2")) {
			assertThat(b.getField(k)).as(k).isIn("", "Off", null);
		}
		// Prepared is not sent
		JsonNode after = enrollment(e);
		assertThat(after.get("status").asText()).isEqualTo("Not started");
		assertThat(after.get("history").toString()).contains("CMS-855I was prepared", "Not sent yet");
	}

	@Test
	void everyBoxOfEveryChoiceExists() throws Exception {
		complete();
		String e = enroll("Medicare", group);
		String url = OPS + "enrollments/" + e + "/forms/CMS-855I";
		for (String reason : Cms855i.REASONS.keySet()) {
			call(post(url), choices(reason, "BOTH", "Nurse Practitioner"), 201);
		}
		call(post(url), choices("NEW", "OWN_ONLY", "Neurology"), 201);
		assertThat(call(post(url + "/preview"), choices("JOIN_GROUP", "GROUP_ONLY", "Neurology"), 200).get("byHand").toString()).contains("Section 3");
		call(post(url), choices("JOIN_GROUP", "OWN_ONLY", "Neurology"), 400);
		call(post(url), "{\"reason\":\"ODD\",\"practice\":\"BOTH\"}", 400);
		Map<String, String> boxes = new java.util.LinkedHashMap<>();
		for (String s : Cms855i.specialties()) {
			StaffMember m = new StaffMember();
			m.setFirstName("A");
			var filled = Cms855i.fill(new ApplicationFile.Facts(m, Map.of(), null, null, List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of(), List.of(), Map.of(), List.of()), null, new PayerForms.Choices("NEW", "GROUP_ONLY", s, "x", "HOME", null, null));
			assertThat(filled.missing()).as(s).doesNotContain("Medicare specialty");
			boxes.putAll(filled.boxes());
		}
		// Writing fails when the PDF has no such box
		assertThat(new PdfReader(PayerForms.write(Cms855i.RESOURCE, boxes)).getNumberOfPages()).isEqualTo(26);
	}

	@Test
	void suggestsRevalidationWhenThePayerAlreadyApproved() throws Exception {
		String e = enroll("Medicare", group);
		jdbc.update("UPDATE ops_payer_enrollments SET status = 'Approved' WHERE id = ?", UUID.fromString(e));
		assertThat(call(post(OPS + "enrollments/" + e + "/forms/CMS-855I/preview"), null, 200).get("choices").get("reason").asText()).isEqualTo("REVALIDATE");
	}

	@Test
	void fillsTheTexasFormForTexasHealthPlansOnly() throws Exception {
		complete();
		String file = OPS + "application/" + provider.getId();
		jdbc.update("UPDATE staff_members SET board_status = 'Board certified', board_name = 'ABIM', street = '9 Oak St', city = 'Austin', state = 'TX', zip = '78702', home_phone = '5125550111', license_expires_on = '2027-06-01', dea_expires_on = '2027-02-03', languages = 'Spanish' WHERE id = ?", provider.getId());
		call(put(file + "/details"), Map.ofEntries(Map.entry("licenseIssued", "2010-06-01"), Map.entry("deaIssued", "2011-02-03"), Map.entry("boardIssued", "2012-08-01"), Map.entry("gender", "Female"), Map.entry("birthCity", "Tampa"),
				Map.entry("birthState", "FL"), Map.entry("birthCountry", "United States"), Map.entry("medicareNumber", "TXB1"), Map.entry("covering", "Dr. Ana Bell; Dr. Raj Shah")), 200);
		Map<String, String> tabs = new java.util.HashMap<>();
		call(get(file), null, 200).get("records").forEach(t -> tabs.put(t.get("code").asText(), t.get("tabId").asText()));
		call(post(file + "/records"), "{\"tabId\":\"" + tabs.get("eres") + "\",\"vals\":{\"kind\":\"Fellowship\",\"spec\":\"Cardiology\",\"inst\":\"UT Southwestern\",\"from\":\"2011-07-01\",\"to\":\"2014-06-30\"}}", 200);
		call(post(file + "/records"), "{\"tabId\":\"" + tabs.get("eres") + "\",\"vals\":{\"kind\":\"Residency\",\"spec\":\"Internal medicine\",\"inst\":\"Baylor\",\"from\":\"2008-07-01\",\"to\":\"2011-06-30\"}}", 200);
		call(post(file + "/records"), "{\"tabId\":\"" + tabs.get("mal") + "\",\"vals\":{\"carrier\":\"MedPro\",\"policy\":\"MP-77\",\"limits\":\"1,000,000 / 3,000,000\",\"exp\":\"2027-05-01\"}}", 200);
		for (String v : List.of("{\"employer\":\"Bay Heart LLC\",\"title\":\"Cardiologist\",\"from\":\"2020-02-01\",\"city\":\"Austin\",\"state\":\"TX\"}",
				"{\"employer\":\"Old Clinic\",\"title\":\"Cardiologist\",\"from\":\"2014-08-01\",\"to\":\"2019-06-30\",\"reason\":\"Moved\"}")) {
			call(post(file + "/entries"), "{\"kind\":\"WORK\",\"vals\":" + v + "}", 200);
		}
		call(post(file + "/entries"), "{\"kind\":\"GAP\",\"vals\":{\"from\":\"2019-07-01\",\"to\":\"2020-01-31\",\"explanation\":\"Family leave\"}}", 200);
		for (String n : List.of("Ann Lee", "Bo Kim", "Cy Fox")) {
			call(post(file + "/entries"), "{\"kind\":\"REFERENCE\",\"vals\":{\"name\":\"" + n + "\",\"title\":\"MD\",\"relationship\":\"Colleague\",\"phone\":\"5125550199\"}}", 200);
		}
		jdbc.update("UPDATE ops_locations SET vals = vals || '{\"monday\":\"08:00-18:30\",\"tuesday\":\"13:00-17:00\"}'::jsonb WHERE organization_id = ?", org);
		String e = enroll("Aetna", group);
		assertThat(call(get(OPS + "enrollments/" + e + "/forms"), null, 200).get(0).get("code").asText()).isEqualTo("LHL234");
		assertThat(call(get(OPS + "enrollments/" + enroll("Medicare", group) + "/forms"), null, 200).get(0).get("code").asText()).isEqualTo("CMS-855I");
		String url = OPS + "enrollments/" + e + "/forms/LHL234";
		assertThat(texts(call(post(url + "/preview"), null, 200).get("missing"))).containsExactly("Type of service");
		Map<String, Object> c = Map.of("practice", "Group Single Specialty", "mailTo", "OFFICE", "startsOn", TODAY.plusDays(9).toString());
		assertThat(texts(call(post(url + "/preview"), c, 200).get("missing"))).isEmpty();
		byte[] pdf = bytes(OPS + "files/" + call(post(url), c, 201).get("id").asText() + "/content");
		Files.write(Path.of("target", "lhl234-filled.pdf"), pdf);
		PdfReader r = new PdfReader(pdf);
		assertThat(r.getNumberOfPages()).isEqualTo(20);
		AcroFields b = r.getAcroFields();
		Map<String, String> want = Map.ofEntries(Map.entry("LAST NAME_1", "Reed"), Map.entry("Female_1", "On"), Map.entry("PLACE OF BIRTH_2", "Tampa, FL"), Map.entry("DATE OF BIRTH MMDDYYYY_2", "03/04/1980"), Map.entry("DEGREE__3", "MD"),
				Map.entry("Residency_6", "On"), Map.entry("INSTITUTION", "Baylor"), Map.entry("Fellowship_12", "On"), Map.entry("INSTITUTION_2", "UT Southwestern"), Map.entry("LICENSE NUMBER", "ME1"), Map.entry("Do you currently practice in this state?_100", "Yes"),
				Map.entry("DEA Number:", "BR1234567"), Map.entry("ARE YOU A PARTICIPATING MEDICARE PROVIDER? Yes_21", "On"), Map.entry("BOARD CERTIFIED? Yes", "On"), Map.entry("INITIAL CERTIFICATION DATE (MM/YYYY)", "08/2012"),
				Map.entry("CURRENT PRACTICE/EMPLOYER NAME", "Bay Heart LLC"), Map.entry("START DATE/END DATE (MM/YYYY TO MM/YYYY)", "02/2020 to present"), Map.entry("PREVIOUS PRACTICE/EMPLOYER NAME", "Old Clinic"), Map.entry("REASON FOR DISCONTINUANCE", "Moved"),
				Map.entry("Gap start date_af_date", "07/2019"), Map.entry("Gap explanation", "Family leave"), Map.entry("2 NAMETITLE", "Bo Kim, MD"), Map.entry("AMOUNT OF COVERAGE AGGREGATE_16", "3,000,000"), Map.entry("Colleague name_20", "Dr. Raj Shah"),
				Map.entry("Group Single Specialty_5", "On"), Map.entry("TAX ID NUMBER_19", "12-3456789"), Map.entry("ARE YOU CURRENTLY PRACTICING AT THIS LOCATION?_100", "No"), Map.entry("Evening_1.0", "5:00 PM - 6:30 PM"),
				Map.entry("Afternoon_1.1", "1:00 PM - 5:00 PM"), Map.entry("Wednesday_3", "On"), Map.entry("Last 4 digits of SSN or NPI (PLEASE PRINT OR TYPE)", "1234567893"));
		want.forEach((k, v) -> assertThat(b.getField(k)).as(k).isEqualTo(v));
		// Only the provider states these
		for (Object k : b.getFields().keySet()) {
			String n = k.toString();
			if (n.startsWith("Ha") && n.endsWith("?") || n.startsWith("SOCIAL SECURITY") || n.equals("DATE (MM/DD/ YYYY)") || n.startsWith("ARE YOU ELIGIBLE")) {
				assertThat(b.getField(n)).as(n).isIn("", "Off", null);
			}
		}
		// Another state has its own rules, and Medicaid its own form
		jdbc.update("UPDATE ops_payer_enrollments SET state = 'FL' WHERE id = ?", UUID.fromString(e));
		assertThat(call(get(OPS + "enrollments/" + e + "/forms"), null, 200)).isEmpty();
		call(post(url + "/preview"), null, 400);
		assertThat(call(get(OPS + "enrollments/" + enroll("Medicaid", group) + "/forms"), null, 200)).isEmpty();
	}

	@Test
	void thePacketHoldsWhatIsOnFileAndWarnsAboutTheRest() throws Exception {
		String e = enroll("Aetna", group);
		mvc.perform(get(OPS + "enrollments/" + e + "/packet").cookie(owner)).andReturn();
		assertThat(mvc.perform(get(OPS + "enrollments/" + e + "/packet").cookie(owner)).andReturn().getResponse().getStatus()).isEqualTo(400);
		for (String[] d : new String[][] { { "License copy", TODAY.minusDays(1).toString() }, { "W-9", "" } }) {
			var up = multipart(OPS + "files").file(new MockMultipartFile("file", "a/b.pdf", "application/pdf", "%PDF-1.4 x".getBytes())).param("space", "VAULT").param("staffId", provider.getId().toString()).param("docType", d[0]);
			assertThat(mvc.perform((d[1].isEmpty() ? up : up.param("expiresOn", d[1])).cookie(owner)).andReturn().getResponse().getStatus()).isEqualTo(201);
		}
		String papers = call(get(OPS + "enrollments/" + e + "/papers"), null, 200).toString();
		assertThat(papers).contains("\"License copy\"", "EXPIRED", "DEA certificate", "MISSING", "Filled form");
		List<String> names = new ArrayList<>();
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes(OPS + "enrollments/" + e + "/packet")))) {
			for (var x = zip.getNextEntry(); x != null; x = zip.getNextEntry()) {
				names.add(x.getName());
				assertThat(new String(zip.readAllBytes(), StandardCharsets.UTF_8)).startsWith("%PDF");
			}
		}
		assertThat(names).hasSize(2).allMatch(n -> !n.contains("/"));
	}

	@Test
	void theStatusChangesOnlyWhenSomeoneSaysItWasSent() throws Exception {
		String e = enroll("Aetna", group);
		call(get(OPS + "enrollments/" + e + "/follow-up"), null, 400);
		call(post(OPS + "enrollments/" + e + "/sent"), "{\"on\":\"" + TODAY.plusDays(1) + "\"}", 400);
		call(post(OPS + "enrollments/" + e + "/sent"), "{\"on\":\"" + TODAY.minusDays(20) + "\"}", 204);
		assertThat(enrollment(e).get("status").asText()).isEqualTo("Application submitted");
		String text = call(get(OPS + "enrollments/" + e + "/follow-up"), null, 200).get("text").asText();
		assertThat(text).contains("1234567893", "Bay Heart LLC", "20 days ago");
		call(post(OPS + "enrollments/" + e + "/follow-up"), "{\"on\":\"" + TODAY.plusDays(14) + "\"}", 204);
		assertThat(enrollment(e).get("followUpOn").asText()).isEqualTo(TODAY.plusDays(14).toString());
	}

	@Test
	void theCopySheetHasFullAnswersAndOnlyTheOfficeOpensIt() throws Exception {
		complete();
		enroll("Aetna", group);
		String url = OPS + "application/" + provider.getId() + "/copy-sheet";
		assertThat(call(get(url), null, 200).toString()).contains("BR1234567", "03/04/1980", "University of Texas", "05/20/2008", "Bay Heart LLC", "Main office");
		call(memberSession(org, "PROVIDER"), get(url), null, 403);
		Cookie other = memberSession(practice(1).getId(), "OWNER");
		call(other, get(url), null, 404);
		call(other, post(OPS + "enrollments/" + enroll("Medicare", group) + "/forms/CMS-855I/preview"), null, 404);
	}
}
