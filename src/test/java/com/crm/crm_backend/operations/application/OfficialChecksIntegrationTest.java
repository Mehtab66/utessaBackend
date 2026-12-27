package com.crm.crm_backend.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.application.NpiRegistryClient;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.tenant.TenantContext;

import jakarta.servlet.http.Cookie;

/** Exclusion lists, NPI checks, CAQH dates and the history of checks, without any real website. */
@AutoConfigureMockMvc
@TestPropertySource(properties = { "exclusions.oig-url=http://127.0.0.1:1/list.csv", "exclusions.sam-api-key=" })
class OfficialChecksIntegrationTest extends BillingIntegrationTestBase {

	private static final String OIG_HEAD = "LASTNAME,FIRSTNAME,MIDNAME,BUSNAME,GENERAL,SPECIALTY,UPIN,NPI,DOB,ADDRESS,CITY,STATE,ZIP,EXCLTYPE,EXCLDATE,REINDATE,WAIVERDATE,WVRSTATE\n";
	private static final String SAM_HEAD = "Classification,Name,Prefix,First,Middle,Last,Suffix,Address 1,City,State / Province,Excluding Agency,Exclusion Type,Active Date,Termination Date,NPI\n";
	private static final LocalDate DAY = LocalDate.of(2026, 12, 10);

	@MockitoBean
	NpiRegistryClient registry;
	@Autowired
	OfficialChecks checks;
	@Autowired
	ExclusionLists lists;
	@Autowired
	StaffMemberRepository staff;
	@Autowired
	JdbcTemplate jdbc;
	@Autowired
	MockMvc mvc;

	UUID org;
	Cookie owner;

	@BeforeEach
	void setUp() {
		org = practice(1).getId();
		owner = memberSession(org, "OWNER");
		emptyLists();
		when(registry.search(any())).thenReturn(List.of());
	}

	@AfterEach
	void emptyLists() {
		jdbc.update("DELETE FROM exclusion_entries");
		jdbc.update("UPDATE exclusion_lists SET list_date = NULL, entries = 0, loaded_at = NULL, checked_at = NULL, last_modified = NULL, error = NULL, failed_since = NULL");
	}

	private static String oig(String last, String first, String npi, String born) {
		return "\"" + last + "\",\"" + first + "\",\"\",\"\",\"X\",\"Y\",\"\",\"" + npi + "\",\"" + born
				+ "\",\"1 MAIN ST\",\"TAMPA\",\"FL\",\"33601\",\"1128a1\",\"20200120\",\"00000000\",\"00000000\",\"\"\n";
	}

	private void loadOig(LocalDate day, String... rows) throws Exception {
		lists.replace("OIG", new StringReader(OIG_HEAD + String.join("", rows)), day, 0);
	}

	private StaffMember person(String first, String last, LocalDate born, String npi, boolean provider) {
		StaffMember m = new StaffMember();
		m.setOrganizationId(org);
		m.setFirstName(first);
		m.setLastName(last);
		m.setDateOfBirth(born);
		m.setNpi(npi);
		m.setJobTitle("Nurse");
		m.setCategory("Clinical");
		m.setProvider(provider);
		m.setStatus(EmploymentStatus.ACTIVE);
		return TenantContext.callAs(org, () -> staff.saveAndFlush(m));
	}

	private void change(StaffMember m, Consumer<StaffMember> edit) {
		TenantContext.callAs(org, () -> {
			StaffMember x = staff.findById(m.getId()).orElseThrow();
			edit.accept(x);
			return staff.saveAndFlush(x);
		});
	}

	private void run() {
		TenantContext.callAs(org, () -> checks.checkPractice(org, 50));
	}

	private List<String> open(StaffMember m) {
		return checks.problems(org).getOrDefault(m.getId(), List.of()).stream().map(f -> f.source() + ":" + f.status()).toList();
	}

	private OfficialChecks.Finding first(StaffMember m) {
		return checks.problems(org).get(m.getId()).get(0);
	}

	private ResultActions send(Cookie who, String path, String body) throws Exception {
		return mvc.perform(post("/api/v1/operations/checks/" + path).cookie(who).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private static NpiResult registered(String npi, String name, String status) {
		return new NpiResult(npi, name, null, null, null, null, null, null, null, null, null, "Individual", false, null, List.of(), null, null, null, null, List.of(), null, null, status);
	}

	@Test
	void findsPeopleOnTheListAndLeavesOthersAlone() throws Exception {
		LocalDate born = LocalDate.of(1970, 5, 1);
		StaffMember same = person("Mary", "O'Neil-Smith", born, null, false);
		StaffMember otherBirthDate = person("John", "Doe", LocalDate.of(1990, 1, 1), null, true);
		StaffMember noBirthDate = person("Jane", "Roe", null, null, true);
		StaffMember byNpi = person("Someone", "Married", LocalDate.of(1980, 2, 2), "1234567893", true);
		StaffMember left = person("Mary", "Smith", born, null, false);
		change(left, x -> x.setStatus(EmploymentStatus.INACTIVE));
		loadOig(DAY, oig("O'NEIL SMITH", "MARY", "0000000000", "19700501"), oig("DOE", "JOHN", "0000000000", "19600101"),
				oig("ROE", "JANE", "0000000000", "19650101"), oig("MAIDEN", "ANOTHER", "1234567893", "19800202"));
		run();
		assertThat(open(same)).containsExactly("OIG:OPEN");
		assertThat(open(otherBirthDate)).isEmpty();
		assertThat(open(noBirthDate)).containsExactly("OIG:OPEN");
		assertThat(open(byNpi)).contains("OIG:OPEN");
		assertThat(open(left)).isEmpty();
	}

	@Test
	void aClearedMatchStaysClearedAndNeedsAReason() throws Exception {
		StaffMember m = person("Jane", "Roe", null, null, true);
		loadOig(DAY, oig("ROE", "JANE", "0000000000", "19650101"));
		run();
		String path = "findings/" + first(m).id() + "/review";
		send(owner, path, "{\"status\":\"CLEARED\",\"reason\":\" \"}").andExpect(status().isBadRequest());
		send(memberSession(practice(1).getId(), "OWNER"), path, "{\"status\":\"CLEARED\",\"reason\":\"x\"}").andExpect(status().isNotFound());
		send(owner, path, "{\"status\":\"CLEARED\",\"reason\":\"Checked on the OIG website\"}").andExpect(status().isOk())
				.andExpect(jsonPath("$.findings[0].status").value("CLEARED")).andExpect(jsonPath("$.findings[0].reason").value("Checked on the OIG website"));
		loadOig(DAY.plusDays(28), oig("ROE", "JANE", "0000000000", "19650101"));
		run();
		assertThat(open(m)).isEmpty();
		// Someone new with the same name is a new finding
		loadOig(DAY.plusDays(29), oig("ROE", "JANE", "0000000000", "19650101"), oig("ROE", "JANE", "0000000000", "19880101"));
		run();
		assertThat(open(m)).containsExactly("OIG:OPEN");
	}

	@Test
	void confirmedMatchShowsInCompliance() throws Exception {
		StaffMember m = person("Jane", "Roe", null, null, true);
		loadOig(DAY, oig("ROE", "JANE", "0000000000", "19650101"));
		run();
		send(owner, "findings/" + first(m).id() + "/review", "{\"status\":\"CONFIRMED\",\"reason\":\"SSN matches\"}").andExpect(status().isOk());
		mvc.perform(get("/api/v1/operations/compliance/providers").cookie(owner)).andExpect(status().isOk())
				.andExpect(jsonPath("$[0].status").value("Action needed"))
				.andExpect(jsonPath("$[0].openItems[?(@.kind == 'Checks')].label").value("Confirmed match on the OIG exclusion list"));
	}

	@Test
	void checksAgainWhenSomethingChangesAndKeepsOneRowAMonth() throws Exception {
		StaffMember m = person("Jane", "Roe", LocalDate.of(1990, 1, 1), null, false);
		loadOig(DAY, oig("DOE", "JANE", "0000000000", "19900101"));
		run();
		loadOig(DAY.plusDays(1), oig("DOE", "JANE", "0000000000", "19900101"));
		run();
		assertThat(open(m)).isEmpty();
		assertThat(rows(m)).isEqualTo(1);
		change(m, x -> x.setLastName("Doe"));
		run();
		assertThat(open(m)).containsExactly("OIG:OPEN");
		assertThat(rows(m)).isEqualTo(2);
		loadOig(DAY.plusDays(2), oig("OTHER", "PERSON", "0000000000", "19900101"));
		run();
		assertThat(open(m)).isEmpty();
	}

	private int rows(StaffMember m) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM ops_checks WHERE staff_id = ? AND source = 'OIG'", Integer.class, m.getId());
	}

	@Test
	void aBadFileOrDownloadKeepsTheOldListAndSaysSo() throws Exception {
		loadOig(DAY, oig("ROE", "JANE", "0000000000", "19650101"), oig("DOE", "JOHN", "0000000000", "19600101"), oig("POE", "ED", "0000000000", "19600101"),
				oig("LOW", "ANN", "0000000000", "19600101"));
		assertThatThrownBy(() -> loadOig(DAY.plusDays(30), oig("ROE", "JANE", "0000000000", "19650101"))).hasMessageContaining("incomplete");
		assertThatThrownBy(() -> lists.replace("OIG", new StringReader("a,b\n1,2\n"), DAY, 0)).hasMessageContaining("layout");
		assertThatThrownBy(() -> lists.replace("OIG", new StringReader(OIG_HEAD + "\"ROE\",\"JA"), DAY, 0)).hasMessageContaining("too early");
		lists.refresh();
		ExclusionLists.ListStatus oig = lists.status().get(0);
		assertThat(oig.error()).isEqualTo("The list could not be downloaded.");
		assertThat(oig.listDate()).isEqualTo(DAY);
		assertThat(oig.entries()).isEqualTo(4);
		assertThat(lists.status().get(1).setUp()).isFalse();
		mvc.perform(get("/api/v1/operations/checks").cookie(owner)).andExpect(status().isOk()).andExpect(jsonPath("$.lists[0].error").value("The list could not be downloaded."));
	}

	@Test
	void readsTheSamFileAndSkipsCompaniesAndEndedEntries() throws Exception {
		String csv = SAM_HEAD + "Firm,\"ROE, INC\",,,,,,,,,HHS,Prohibition,01/01/2020,Indefinite,\n"
				+ "Individual,,,Jane,,Roe,,\"1 Main, St\",Tampa,FL,OPM,Prohibition,01/01/2020,Indefinite,\n"
				+ "Individual,,,John,,Doe,,x,Tampa,FL,HHS,Prohibition,01/01/2020,Indefinite,\n"
				+ "Individual,,,Ann,,Low,,x,Tampa,FL,OPM,Prohibition,01/01/2020,01/01/2021,\n";
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry("SAM_Exclusions_Public_Extract_V2_26344.CSV"));
			zip.write(csv.getBytes(StandardCharsets.UTF_8));
		}
		loadOig(DAY, oig("DOE", "JOHN", "0000000000", "19600101"));
		lists.loadSamZip(new ByteArrayInputStream(out.toByteArray()), 0);
		assertThat(lists.status().get(1).entries()).isEqualTo(2);
		assertThat(lists.status().get(1).listDate()).isEqualTo(DAY);
		StaffMember roe = person("Jane", "Roe", LocalDate.of(1990, 1, 1), null, false);
		// OIG knows the birth date behind this HHS entry, and it is another one
		StaffMember doe = person("John", "Doe", LocalDate.of(1990, 1, 1), null, false);
		StaffMember low = person("Ann", "Low", null, null, false);
		run();
		assertThat(open(roe)).containsExactly("SAM:OPEN");
		assertThat(open(doe)).isEmpty();
		assertThat(open(low)).isEmpty();
	}

	@Test
	void npiProblemsAreFound() throws Exception {
		StaffMember good = person("Chris", "Nguyen", null, "1000000001", true);
		StaffMember off = person("Ann", "Low", null, "1000000002", true);
		StaffMember other = person("Jane", "Roe", null, "1000000003", true);
		StaffMember unknown = person("Ed", "Poe", null, "1000000004", true);
		when(registry.search(any())).thenAnswer(i -> switch (((NpiRegistryClient.Query) i.getArgument(0)).npi()) {
			case "1000000001" -> List.of(registered("1000000001", "Christopher Nguyen", "Active"));
			case "1000000002" -> List.of(registered("1000000002", "Ann Low", "Inactive"));
			case "1000000003" -> List.of(registered("1000000003", "Peter Pan", "Active"));
			default -> List.of();
		});
		run();
		assertThat(open(good)).isEmpty();
		assertThat(first(off).title()).isEqualTo("NPI is not active");
		assertThat(first(other).title()).isEqualTo("NPI registry shows another name");
		assertThat(first(unknown).title()).isEqualTo("NPI not found in the registry");
		change(unknown, x -> x.setNpi(null));
		run();
		assertThat(open(unknown)).isEmpty();
		mvc.perform(get("/api/v1/operations/npi/1000000001").cookie(owner)).andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Christopher Nguyen"));
		mvc.perform(get("/api/v1/operations/npi/1000000009").cookie(owner)).andExpect(status().isNotFound());
		mvc.perform(get("/api/v1/operations/npi/12").cookie(owner)).andExpect(status().isBadRequest());
	}

	@Test
	void aSilentRegistryIsNotAResult() {
		StaffMember m = person("Jane", "Roe", null, "1000000003", true);
		when(registry.search(any())).thenThrow(ApiException.badRequest("Could not reach the NPI Registry."));
		run();
		assertThat(open(m)).isEmpty();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ops_checks WHERE staff_id = ?", Integer.class, m.getId())).isZero();
	}

	@Test
	void caqhDueDateAndHandChecks() throws Exception {
		StaffMember m = person("Jane", "Roe", null, null, true);
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		String path = "people/" + m.getId() + "/";
		send(owner, path + "caqh", "{\"attestedOn\":\"" + today + "\",\"illinois\":false}").andExpect(status().isBadRequest());
		change(m, x -> x.setCaqhId("123"));
		send(owner, path + "caqh", "{\"attestedOn\":\"" + today + "\",\"illinois\":false}").andExpect(status().isOk())
				.andExpect(jsonPath("$.caqh.dueOn").value(today.plusDays(120).toString()));
		send(owner, path + "caqh", "{\"attestedOn\":\"" + today.minusDays(100) + "\",\"illinois\":true}").andExpect(status().isOk())
				.andExpect(jsonPath("$.caqh.dueOn").value(today.plusDays(80).toString()));
		send(owner, path + "caqh", "{\"attestedOn\":\"" + today.plusDays(5) + "\",\"illinois\":true}").andExpect(status().isBadRequest());

		send(owner, path + "record", "{\"source\":\"NPDB\",\"checkedOn\":\"" + today + "\",\"result\":\"FOUND\"}").andExpect(status().isBadRequest());
		send(owner, path + "record", "{\"source\":\"NPDB\",\"checkedOn\":\"" + today + "\",\"result\":\"FOUND\",\"note\":\"One report\"}").andExpect(status().isOk());
		assertThat(open(m)).containsExactly("NPDB:CONFIRMED");
		send(owner, path + "record", "{\"source\":\"NPDB\",\"checkedOn\":\"" + today.minusDays(40) + "\",\"result\":\"CLEAR\"}").andExpect(status().isOk());
		assertThat(open(m)).containsExactly("NPDB:CONFIRMED");
		send(owner, path + "record", "{\"source\":\"NPDB\",\"checkedOn\":\"" + today + "\",\"result\":\"CLEAR\"}").andExpect(status().isOk());
		assertThat(open(m)).isEmpty();
		send(owner, path + "record", "{\"source\":\"OIG\",\"checkedOn\":\"" + today + "\",\"result\":\"CLEAR\"}").andExpect(status().isBadRequest());
	}

	@Test
	void theProviderConfirmsCaqhInTheirOwnProfile() throws Exception {
		Cookie doctor = memberSession(org, "PROVIDER");
		UUID login = jdbc.queryForObject("SELECT user_id FROM memberships WHERE organization_id = ? AND role::text = 'PROVIDER' ORDER BY created_at DESC LIMIT 1", UUID.class, org);
		StaffMember m = person("Jane", "Roe", null, null, true);
		change(m, x -> {
			x.setCaqhId("123");
			x.setUserId(login);
		});
		LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(3);
		mvc.perform(post("/api/v1/me/profile/caqh").cookie(doctor).contentType(MediaType.APPLICATION_JSON).content("{\"attestedOn\":\"" + day + "\",\"illinois\":true}"))
				.andExpect(status().isOk());
		mvc.perform(get("/api/v1/operations/checks/people/" + m.getId()).cookie(owner)).andExpect(status().isOk())
				.andExpect(jsonPath("$.caqh.dueOn").value(day.plusDays(180).toString())).andExpect(jsonPath("$.checks[0].checkedBy").value("Jane Roe"));
	}

	@Test
	void onlyPeopleWithThePermissionSeeChecks() throws Exception {
		StaffMember m = person("Jane", "Roe", null, null, true);
		Cookie front = memberSession(org, "FRONT");
		mvc.perform(get("/api/v1/operations/checks").cookie(front)).andExpect(status().isForbidden());
		mvc.perform(get("/api/v1/operations/checks/people/" + m.getId()).cookie(front)).andExpect(status().isForbidden());
		mvc.perform(get("/api/v1/operations/npi/1000000001").cookie(front)).andExpect(status().isForbidden());
	}
}
