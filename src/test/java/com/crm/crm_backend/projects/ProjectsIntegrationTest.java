package com.crm.crm_backend.projects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.crm.crm_backend.billing.BillingIntegrationTestBase;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.organization.domain.Membership;
import com.crm.crm_backend.organization.domain.OrgRole;
import com.crm.crm_backend.organization.infrastructure.MembershipRepository;
import com.crm.crm_backend.projects.application.ProjectJobs;
import com.crm.crm_backend.shared.security.JwtService;
import com.crm.crm_backend.shared.security.SessionCookieService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;

/** Projects end to end over HTTP: projects, templates, the board, checklists, comments, alerts, statuses and access. */
@AutoConfigureMockMvc
class ProjectsIntegrationTest extends BillingIntegrationTestBase {

	@Autowired
	MockMvc mvc;
	@Autowired
	JwtService jwt;
	@Autowired
	ObjectMapper json;
	@Autowired
	UserRepository users;
	@Autowired
	MembershipRepository memberships;
	@Autowired
	ProjectJobs jobs;
	@Autowired
	JdbcTemplate jdbc;

	UUID org;
	Person owner;
	Person manager;
	Person staff;

	record Person(UUID id, Cookie session, String name) {
	}

	@BeforeEach
	void setUp() throws Exception {
		org = practice(1).getId();
		owner = person(org, "OWNER", "Olivia Owner");
		manager = person(org, "MANAGER", "Marco Manager");
		staff = person(org, "FRONT", "Sam Staff");
		// Same calendar day as the test's LocalDate.now()
		ok(owner, put("/api/v1/projects/settings"), "{\"timezone\":\"" + java.time.ZoneId.systemDefault().getId() + "\"}");
	}

	private Person person(UUID orgId, String role, String name) {
		User u = new User();
		u.setEmail(role.toLowerCase() + "-" + UUID.randomUUID() + "@example.test");
		u.setPasswordHash("x");
		u.setFullName(name);
		u.setEmailVerified(true);
		u = users.saveAndFlush(u);
		Membership m = new Membership();
		m.setUserId(u.getId());
		m.setOrganizationId(orgId);
		m.setRole(OrgRole.valueOf(role));
		memberships.saveAndFlush(m);
		String token = jwt.generateToken(u.getId(), orgId, u.getEmail(), role, true, false);
		return new Person(u.getId(), new Cookie(SessionCookieService.COOKIE_NAME, token), name);
	}

	private ResultActions send(Person who, MockHttpServletRequestBuilder req, String body) throws Exception {
		req.cookie(who.session());
		if (body != null) {
			req.contentType(MediaType.APPLICATION_JSON).content(body);
		}
		return mvc.perform(req);
	}

	private JsonNode body(MvcResult r) throws Exception {
		return json.readTree(r.getResponse().getContentAsString());
	}

	private JsonNode ok(Person who, MockHttpServletRequestBuilder req, String body) throws Exception {
		return body(send(who, req, body).andExpect(status().is2xxSuccessful()).andReturn());
	}

	private JsonNode statuses(Person who) throws Exception {
		return ok(who, get("/api/v1/projects/statuses"), null);
	}

	private String statusId(Person who, String name) throws Exception {
		for (JsonNode s : statuses(who)) {
			if (s.get("name").asText().equals(name)) {
				return s.get("id").asText();
			}
		}
		throw new AssertionError("No status " + name);
	}

	private String project(Person who, String name) throws Exception {
		return ok(who, post("/api/v1/projects"), "{\"name\":\"" + name + "\"}").get("project").get("id").asText();
	}

	private String task(Person who, String projectId, String extra) throws Exception {
		return ok(who, post("/api/v1/projects/" + projectId + "/tasks"), "{\"title\":\"Call the landlord\"" + extra + "}")
				.get("task").get("id").asText();
	}

	private List<JsonNode> alerts(Person who) throws Exception {
		List<JsonNode> out = new ArrayList<>();
		ok(who, get("/api/v1/projects/alerts"), null).get("items").forEach(out::add);
		return out;
	}

	@Test
	void defaultStatusesAndMeta() throws Exception {
		JsonNode meta = ok(owner, get("/api/v1/projects/meta"), null);
		assertThat(meta.get("canManage").asBoolean()).isTrue();
		assertThat(meta.get("linkPatients").asBoolean()).isTrue();
		List<String> names = new ArrayList<>();
		meta.get("statuses").forEach(s -> names.add(s.get("name").asText()));
		assertThat(names).containsExactly("Backlog", "To do", "In progress", "Done");
		assertThat(meta.get("statuses").get(3).get("done").asBoolean()).isTrue();
		// Everyone with Projects shows as someone work can be given to
		List<String> people = new ArrayList<>();
		meta.get("people").forEach(p -> people.add(p.get("name").asText()));
		assertThat(people).contains("Olivia Owner", "Marco Manager", "Sam Staff");
		// Staff use projects but don't manage them
		assertThat(ok(staff, get("/api/v1/projects/meta"), null).get("canManage").asBoolean()).isFalse();
	}

	@Test
	void builtInTemplateFillsTheProject() throws Exception {
		JsonNode templates = ok(owner, get("/api/v1/projects/templates"), null);
		assertThat(templates.size()).isGreaterThanOrEqualTo(4);
		JsonNode created = ok(owner, post("/api/v1/projects"), """
				{"name":"Dr. Lee onboarding","startDate":"2027-01-04","templateId":"builtin:provider-onboarding"}
				""");
		JsonNode tasks = created.get("tasks");
		assertThat(tasks.size()).isEqualTo(8);
		assertThat(created.get("project").get("totalTasks").asInt()).isEqualTo(8);
		assertThat(created.get("project").get("ownerUserId").asText()).isEqualTo(owner.id().toString());
		// The end date comes from the last task (day 90)
		assertThat(created.get("project").get("endDate").asText()).isEqualTo("2027-04-04");
		JsonNode first = tasks.get(0);
		assertThat(first.get("dueDate").asText()).isEqualTo("2027-01-09");
		assertThat(first.get("checksTotal").asInt()).isEqualTo(6);
		assertThat(first.get("statusName").asText()).isEqualTo("Backlog");
	}

	@Test
	void staffWorkTasksButCannotManageProjects() throws Exception {
		send(staff, post("/api/v1/projects"), "{\"name\":\"Nope\"}").andExpect(status().isForbidden());
		String pid = project(owner, "Front desk cleanup");

		// Staff add a task for themselves and finish it on the board
		String tid = task(staff, pid, ",\"assigneeIds\":[\"" + staff.id() + "\"],\"dueDate\":\"" + LocalDate.now().minusDays(1) + "\"");
		JsonNode summary = ok(staff, get("/api/v1/projects/summary"), null);
		assertThat(summary.get("open").asInt()).isEqualTo(1);
		assertThat(summary.get("overdue").asInt()).isEqualTo(1);
		JsonNode moved = ok(staff, patch("/api/v1/projects/tasks/" + tid + "/move"),
				"{\"statusId\":\"" + statusId(staff, "Done") + "\",\"index\":0}");
		assertThat(moved.get("done").asBoolean()).isTrue();
		assertThat(moved.get("overdue").asBoolean()).isFalse();
		assertThat(ok(staff, get("/api/v1/projects/summary"), null).get("open").asInt()).isZero();

		// Staff can't change the project, delete someone else's task, or customize
		send(staff, put("/api/v1/projects/" + pid), "{\"name\":\"Renamed\"}").andExpect(status().isForbidden());
		String ownersTask = task(owner, pid, "");
		send(staff, delete("/api/v1/projects/tasks/" + ownersTask), null).andExpect(status().isForbidden());
		send(staff, delete("/api/v1/projects/tasks/" + tid), null).andExpect(status().isNoContent());
		send(staff, put("/api/v1/projects/statuses"), "{\"statuses\":[]}").andExpect(status().isForbidden());
		send(staff, delete("/api/v1/projects/" + pid), null).andExpect(status().isForbidden());

		// The owner of a project may edit it even without manager rights
		String own = ok(owner, post("/api/v1/projects"), "{\"name\":\"Staff project\",\"ownerUserId\":\"" + staff.id() + "\"}")
				.get("project").get("id").asText();
		ok(staff, put("/api/v1/projects/" + own), "{\"name\":\"Staff project v2\",\"status\":\"ON_HOLD\"}");
		JsonNode got = ok(staff, get("/api/v1/projects/" + own), null).get("project");
		assertThat(got.get("name").asText()).isEqualTo("Staff project v2");
		assertThat(got.get("status").asText()).isEqualTo("ON_HOLD");
	}

	@Test
	void boardOrderChecklistCommentsAndHistory() throws Exception {
		String pid = project(owner, "New location");
		String todo = statusId(owner, "To do");
		String a = task(owner, pid, ",\"statusId\":\"" + todo + "\"");
		String b = task(owner, pid, ",\"statusId\":\"" + todo + "\"");
		String c = task(owner, pid, ",\"statusId\":\"" + todo + "\"");
		// Drag c to the top
		ok(owner, patch("/api/v1/projects/tasks/" + c + "/move"), "{\"statusId\":\"" + todo + "\",\"index\":0}");
		List<String> order = new ArrayList<>();
		ok(owner, get("/api/v1/projects/" + pid), null).get("tasks").forEach(t -> {
			if (t.get("statusId").asText().equals(todo)) {
				order.add(t.get("id").asText());
			}
		});
		assertThat(order).containsExactly(c, a, b);

		JsonNode d = ok(owner, post("/api/v1/projects/tasks/" + a + "/checks"), "{\"text\":\"Sign lease\"}");
		String check = d.get("checks").get(0).get("id").asText();
		d = ok(owner, put("/api/v1/projects/checks/" + check), "{\"done\":true}");
		assertThat(d.get("task").get("checksDone").asInt()).isEqualTo(1);
		d = ok(staff, post("/api/v1/projects/tasks/" + a + "/comments"), "{\"body\":\"Landlord called back\"}");
		assertThat(d.get("comments").get(0).get("authorName").asText()).isEqualTo("Sam Staff");
		assertThat(d.get("comments").get(0).get("canDelete").asBoolean()).isTrue();
		// The owner (task creator) hears about the comment; the commenter doesn't
		assertThat(alerts(owner)).anyMatch(x -> x.get("kind").asText().equals("COMMENT"));
		assertThat(alerts(staff)).noneMatch(x -> x.get("kind").asText().equals("COMMENT"));

		// Someone else's comment can't be deleted by staff
		String ownerComment = ok(owner, post("/api/v1/projects/tasks/" + a + "/comments"), "{\"body\":\"Thanks\"}")
				.get("comments").get(1).get("id").asText();
		send(staff, delete("/api/v1/projects/comments/" + ownerComment), null).andExpect(status().isForbidden());

		// History records the changes
		d = ok(owner, put("/api/v1/projects/tasks/" + a), """
				{"title":"Sign the lease","statusId":"%s","assigneeIds":["%s"],"dueDate":"2027-02-01","priority":"HIGH"}
				""".formatted(statusId(owner, "In progress"), manager.id()));
		List<String> history = new ArrayList<>();
		d.get("activity").forEach(x -> history.add(x.get("text").asText()));
		assertThat(history).anyMatch(h -> h.contains("moved this to In progress"));
		assertThat(history).anyMatch(h -> h.contains("gave this to Marco Manager"));
		assertThat(history).anyMatch(h -> h.contains("set priority to high"));
		assertThat(alerts(manager)).anyMatch(x -> x.get("kind").asText().equals("ASSIGNED") && x.get("title").asText().contains("Sign the lease"));

		// Bad input
		send(owner, put("/api/v1/projects/tasks/" + a), "{\"title\":\" \"}").andExpect(status().isBadRequest());
		send(owner, put("/api/v1/projects/tasks/" + a), "{\"title\":\"x\",\"startDate\":\"2027-03-01\",\"dueDate\":\"2027-02-01\"}")
				.andExpect(status().isBadRequest());
		send(owner, put("/api/v1/projects/tasks/" + a), "{\"title\":\"x\",\"priority\":\"BOGUS\"}").andExpect(status().isBadRequest());
	}

	@Test
	void remindersAreSentOncePerDueDate() throws Exception {
		String pid = project(owner, "Audit");
		task(owner, pid, ",\"assigneeIds\":[\"" + staff.id() + "\"],\"dueDate\":\"" + LocalDate.now().minusDays(3) + "\"");
		task(owner, pid, ",\"assigneeIds\":[\"" + staff.id() + "\"],\"dueDate\":\"" + LocalDate.now().plusDays(1) + "\"");
		task(owner, pid, ",\"assigneeIds\":[\"" + staff.id() + "\"],\"dueDate\":\"" + LocalDate.now().plusDays(20) + "\"");
		long before = alerts(staff).size(); // the three "new task" alerts

		jobs.remind(org);
		jobs.remind(org);

		List<JsonNode> list = alerts(staff);
		assertThat(list.size() - before).isEqualTo(2);
		assertThat(list).anyMatch(x -> x.get("kind").asText().equals("OVERDUE"));
		assertThat(list).anyMatch(x -> x.get("kind").asText().equals("DUE_SOON"));

		// Turned off: nothing more
		ok(owner, put("/api/v1/projects/settings"), "{\"reminders\":false}");
		task(owner, pid, ",\"assigneeIds\":[\"" + staff.id() + "\"],\"dueDate\":\"" + LocalDate.now().minusDays(1) + "\"");
		assertThat(jobs.remind(org)).isZero();

		// Read them all
		JsonNode read = ok(staff, post("/api/v1/projects/alerts/read-all"), null);
		assertThat(read.get("unread").asInt()).isZero();
	}

	@Test
	void customStatusesMoveTasksWhenOneIsRemoved() throws Exception {
		String pid = project(owner, "EHR switch");
		String backlog = statusId(owner, "Backlog");
		String t = task(owner, pid, ",\"statusId\":\"" + backlog + "\"");
		JsonNode current = statuses(owner);
		// Drop Backlog, rename To do, add Waiting, keep Done
		String body = """
				{"statuses":[
				 {"id":"%s","name":"Next up","tone":"blue","done":false},
				 {"id":"%s","name":"In progress","tone":"amber","done":false},
				 {"name":"Waiting","tone":"ink","done":false},
				 {"id":"%s","name":"Done","tone":"green","done":true}]}
				""".formatted(current.get(1).get("id").asText(), current.get(2).get("id").asText(), current.get(3).get("id").asText());
		JsonNode saved = ok(owner, put("/api/v1/projects/statuses"), body);
		assertThat(saved.size()).isEqualTo(4);
		assertThat(saved.get(0).get("name").asText()).isEqualTo("Next up");
		JsonNode moved = ok(owner, get("/api/v1/projects/tasks/" + t), null).get("task");
		assertThat(moved.get("statusName").asText()).isEqualTo("Next up");

		// Every list needs one open and one done status, with different names
		send(owner, put("/api/v1/projects/statuses"), "{\"statuses\":[{\"name\":\"A\",\"done\":false},{\"name\":\"B\",\"done\":false}]}")
				.andExpect(status().isBadRequest());
		send(owner, put("/api/v1/projects/statuses"), "{\"statuses\":[{\"name\":\"A\",\"done\":false},{\"name\":\"a\",\"done\":true}]}")
				.andExpect(status().isBadRequest());

		// Making a status "done" marks its tasks finished
		JsonNode now = statuses(owner);
		String waiting = now.get(2).get("id").asText();
		String w = task(owner, pid, ",\"statusId\":\"" + waiting + "\"");
		ok(owner, put("/api/v1/projects/statuses"), """
				{"statuses":[
				 {"id":"%s","name":"Next up","tone":"blue","done":false},
				 {"id":"%s","name":"In progress","tone":"amber","done":false},
				 {"id":"%s","name":"Waiting","tone":"ink","done":true},
				 {"id":"%s","name":"Done","tone":"green","done":true}]}
				""".formatted(now.get(0).get("id").asText(), now.get(1).get("id").asText(), waiting, now.get(3).get("id").asText()));
		assertThat(ok(owner, get("/api/v1/projects/tasks/" + w), null).get("task").get("done").asBoolean()).isTrue();
	}

	@Test
	void saveAsTemplateAndReuse() throws Exception {
		String pid = ok(owner, post("/api/v1/projects"), "{\"name\":\"Flu clinic\",\"startDate\":\"2027-10-01\"}").get("project").get("id").asText();
		String t = task(owner, pid, ",\"dueDate\":\"2027-10-05\"");
		ok(owner, post("/api/v1/projects/tasks/" + t + "/checks"), "{\"text\":\"Order vaccines\"}");
		JsonNode tpl = ok(owner, post("/api/v1/projects/" + pid + "/save-template"), "{\"name\":\"Flu clinic template\"}");
		assertThat(tpl.get("builtIn").asBoolean()).isFalse();
		assertThat(tpl.get("tasks").get(0).get("dueDay").asInt()).isEqualTo(4);

		JsonNode next = ok(owner, post("/api/v1/projects"),
				"{\"name\":\"Flu clinic 2028\",\"startDate\":\"2028-10-01\",\"templateId\":\"" + tpl.get("id").asText() + "\"}");
		assertThat(next.get("tasks").get(0).get("dueDate").asText()).isEqualTo("2028-10-05");
		assertThat(next.get("tasks").get(0).get("checksTotal").asInt()).isEqualTo(1);

		send(owner, delete("/api/v1/projects/templates/builtin:ehr-switch"), null).andExpect(status().isBadRequest());
		send(owner, delete("/api/v1/projects/templates/" + tpl.get("id").asText()), null).andExpect(status().isNoContent());
	}

	@Test
	void linksToPatientsAndAccessRules() throws Exception {
		String pid = project(owner, "Patient follow-up");
		// A patient that doesn't exist
		send(owner, post("/api/v1/projects/" + pid + "/tasks"), "{\"title\":\"x\",\"linkType\":\"PATIENT\",\"linkId\":\"" + UUID.randomUUID() + "\"}")
				.andExpect(status().isBadRequest());
		String patient = ok(owner, post("/api/v1/crm/patients"), "{\"firstName\":\"Pat\",\"lastName\":\"Lee\"}").get("id").asText();
		JsonNode d = ok(owner, post("/api/v1/projects/" + pid + "/tasks"),
				"{\"title\":\"Send records\",\"linkType\":\"PATIENT\",\"linkId\":\"" + patient + "\"}");
		assertThat(d.get("task").get("link").get("label").asText()).isEqualTo("Pat Lee");
		String tid = d.get("task").get("id").asText();

		// A role without patient access sees no patient name, and saving the task keeps the link
		Person billing = person(org, "BILLING", "Bea Billing");
		JsonNode seen = ok(billing, get("/api/v1/projects/tasks/" + tid), null).get("task");
		assertThat(seen.get("link").isNull()).isTrue();
		ok(billing, put("/api/v1/projects/tasks/" + tid), "{\"title\":\"Send records today\"}");
		assertThat(ok(owner, get("/api/v1/projects/tasks/" + tid), null).get("task").get("link").get("label").asText()).isEqualTo("Pat Lee");

		// Another practice can't see the project
		UUID other = practice(1).getId();
		Person stranger = person(other, "OWNER", "Other Owner");
		send(stranger, get("/api/v1/projects/" + pid), null).andExpect(status().isNotFound());
		send(stranger, get("/api/v1/projects/tasks/" + tid), null).andExpect(status().isNotFound());

		// A practice whose trial ended can't use Projects
		UUID expired = practice(30).getId();
		Person late = person(expired, "OWNER", "Late Owner");
		send(late, get("/api/v1/projects"), null).andExpect(status().isPaymentRequired());
	}

	@Test
	void homeShowsMyOverdueProjectTasks() throws Exception {
		String pid = project(owner, "Signage");
		task(owner, pid, ",\"assigneeIds\":[\"" + staff.id() + "\"],\"dueDate\":\"" + LocalDate.now().minusDays(2) + "\"");
		send(staff, get("/api/v1/dashboard/summary"), null).andExpect(status().isOk())
				.andExpect(jsonPath("$.attention[0].module").value("pm"));
		// Deleting the project removes its tasks
		send(owner, delete("/api/v1/projects/" + pid), null).andExpect(status().isNoContent());
		assertThat(ok(staff, get("/api/v1/projects/tasks?mine=true"), null).size()).isZero();
	}
	/* ── Phase 1 ────────────────────────────────────────────────────── */

	private List<String> ids(JsonNode list, String field) {
		List<String> out = new ArrayList<>();
		list.forEach(x -> out.add(x.get(field).asText()));
		return out;
	}

	@Test
	void privateProjectsShowOnlyToTheirPeople() throws Exception {
		String pid = ok(owner, post("/api/v1/projects"), "{\"name\":\"Payroll review\",\"visibility\":\"PRIVATE\"}")
				.get("project").get("id").asText();
		// A manager who isn't on it can't see it at all
		assertThat(ids(ok(manager, get("/api/v1/projects"), null), "id")).doesNotContain(pid);
		send(manager, get("/api/v1/projects/" + pid), null).andExpect(status().isNotFound());
		send(staff, get("/api/v1/projects/" + pid), null).andExpect(status().isNotFound());

		// A viewer can read and comment, but not add tasks
		ok(owner, post("/api/v1/projects/" + pid + "/members"), "{\"userId\":\"" + staff.id() + "\",\"role\":\"VIEWER\"}");
		JsonNode seen = ok(staff, get("/api/v1/projects/" + pid), null);
		assertThat(seen.get("project").get("myRole").asText()).isEqualTo("VIEWER");
		String tid = task(owner, pid, "");
		send(staff, post("/api/v1/projects/" + pid + "/tasks"), "{\"title\":\"x\"}").andExpect(status().isForbidden());
		send(staff, put("/api/v1/projects/tasks/" + tid), "{\"title\":\"x\"}").andExpect(status().isForbidden());
		ok(staff, post("/api/v1/projects/tasks/" + tid + "/comments"), "{\"body\":\"Looks right\"}");

		// As a member they can add tasks
		ok(owner, put("/api/v1/projects/" + pid + "/members/" + staff.id()), "{\"role\":\"MEMBER\"}");
		task(staff, pid, "");

		// Giving a task to someone outside the project adds them as a member
		ok(owner, post("/api/v1/projects/" + pid + "/tasks"), "{\"title\":\"Check hours\",\"assigneeIds\":[\"" + manager.id() + "\"]}");
		assertThat(ok(manager, get("/api/v1/projects/" + pid), null).get("project").get("myRole").asText()).isEqualTo("MEMBER");

		// The owner can't be removed or made a viewer
		send(owner, delete("/api/v1/projects/" + pid + "/members/" + owner.id()), null).andExpect(status().isBadRequest());
		send(owner, put("/api/v1/projects/" + pid + "/members/" + owner.id()), "{\"role\":\"VIEWER\"}").andExpect(status().isBadRequest());

		// The practice owner sees private projects made by others
		String mine = ok(manager, post("/api/v1/projects"), "{\"name\":\"Manager only\",\"visibility\":\"PRIVATE\"}")
				.get("project").get("id").asText();
		assertThat(ok(owner, get("/api/v1/projects/" + mine), null).get("project").get("myRole").asText()).isEqualTo("LEAD");
		send(staff, get("/api/v1/projects/" + mine), null).andExpect(status().isNotFound());
	}

	@Test
	void subtasksPeopleLabelsAndBulkChanges() throws Exception {
		String pid = ok(owner, post("/api/v1/projects"), "{\"name\":\"Flu clinic\",\"ownerUserId\":\"" + manager.id() + "\"}")
				.get("project").get("id").asText();
		String label = ok(staff, post("/api/v1/projects/options"), "{\"kind\":\"LABEL\",\"name\":\"Vaccines\",\"tone\":\"teal\"}")
				.get("id").asText();
		JsonNode d = ok(owner, post("/api/v1/projects/" + pid + "/tasks"), """
				{"title":"Order vaccines","assigneeIds":["%s","%s"],"labelIds":["%s"],"priority":"URGENT"}
				""".formatted(staff.id(), manager.id(), label));
		String parent = d.get("task").get("id").asText();
		assertThat(d.get("task").get("assignees").size()).isEqualTo(2);
		assertThat(d.get("task").get("reporterName").asText()).isEqualTo("Olivia Owner");
		assertThat(d.get("task").get("labelIds").size()).isEqualTo(1);

		String sub = ok(staff, post("/api/v1/projects/" + pid + "/tasks"), "{\"title\":\"Count fridge stock\",\"parentId\":\"" + parent + "\"}")
				.get("task").get("id").asText();
		send(staff, post("/api/v1/projects/" + pid + "/tasks"), "{\"title\":\"Too deep\",\"parentId\":\"" + sub + "\"}")
				.andExpect(status().isBadRequest());
		d = ok(owner, get("/api/v1/projects/tasks/" + parent), null);
		assertThat(d.get("subtasks").size()).isEqualTo(1);
		assertThat(d.get("task").get("subtasksTotal").asInt()).isEqualTo(1);

		// Bulk: STAT goes to the project lead with a STAT alert
		String other = task(staff, pid, "");
		JsonNode res = ok(staff, post("/api/v1/projects/tasks/bulk"),
				"{\"taskIds\":[\"" + parent + "\",\"" + other + "\"],\"action\":\"PRIORITY\",\"priority\":\"STAT\"}");
		assertThat(res.get("changed").asInt()).isEqualTo(2);
		assertThat(alerts(manager)).anyMatch(x -> x.get("kind").asText().equals("STAT"));

		res = ok(staff, post("/api/v1/projects/tasks/bulk"),
				"{\"taskIds\":[\"" + parent + "\",\"" + other + "\"],\"action\":\"STATUS\",\"statusId\":\"" + statusId(staff, "Done") + "\"}");
		assertThat(res.get("changed").asInt()).isEqualTo(2);
		res = ok(staff, post("/api/v1/projects/tasks/bulk"), "{\"taskIds\":[\"" + other + "\"],\"action\":\"ADD_LABEL\",\"labelId\":\"" + label + "\"}");
		assertThat(res.get("changed").asInt()).isEqualTo(1);
		res = ok(staff, post("/api/v1/projects/tasks/bulk"), "{\"taskIds\":[\"" + other + "\"],\"action\":\"DUE_DATE\",\"dueDate\":\"2027-05-01\"}");
		assertThat(ok(staff, get("/api/v1/projects/tasks/" + other), null).get("task").get("dueDate").asText()).isEqualTo("2027-05-01");

		// Staff can't delete the owner's task in bulk; it's skipped with a reason
		res = ok(staff, post("/api/v1/projects/tasks/bulk"), "{\"taskIds\":[\"" + parent + "\"],\"action\":\"DELETE\"}");
		assertThat(res.get("changed").asInt()).isZero();
		assertThat(res.get("problems").get(0).asText()).contains("can't delete");

		// Moving a task takes its subtasks along
		String target = project(owner, "Front desk");
		ok(owner, post("/api/v1/projects/tasks/bulk"), "{\"taskIds\":[\"" + parent + "\"],\"action\":\"MOVE\",\"projectId\":\"" + target + "\"}");
		assertThat(ok(owner, get("/api/v1/projects/tasks/" + sub), null).get("task").get("projectId").asText()).isEqualTo(target);
	}

	@Test
	void milestonesArchiveTrashAndAuditTrail() throws Exception {
		String pid = project(owner, "Open new clinic");
		JsonNode ms = ok(owner, post("/api/v1/projects/" + pid + "/milestones"),
				"{\"name\":\"Lease signed\",\"dueDate\":\"" + LocalDate.now().minusDays(1) + "\"}");
		String mid = ms.get(0).get("id").asText();
		assertThat(ms.get(0).get("missed").asBoolean()).isTrue();
		String tid = task(owner, pid, ",\"milestoneId\":\"" + mid + "\",\"assigneeIds\":[\"" + staff.id() + "\"]");
		ms = ok(owner, put("/api/v1/projects/milestones/" + mid), "{\"done\":true}");
		assertThat(ms.get(0).get("missed").asBoolean()).isFalse();
		assertThat(ms.get(0).get("totalTasks").asInt()).isEqualTo(1);
		send(staff, post("/api/v1/projects/" + pid + "/milestones"), "{\"name\":\"x\"}").andExpect(status().isForbidden());

		// Archived projects are read-only and leave My tasks
		ok(owner, post("/api/v1/projects/" + pid + "/archive"), null);
		send(staff, put("/api/v1/projects/tasks/" + tid), "{\"title\":\"x\"}").andExpect(status().isBadRequest());
		assertThat(ok(staff, get("/api/v1/projects/tasks?mine=true"), null).size()).isZero();
		ok(owner, post("/api/v1/projects/" + pid + "/unarchive"), null);
		assertThat(ok(staff, get("/api/v1/projects/tasks?mine=true"), null).size()).isEqualTo(1);

		// Trash: a deleted task can be brought back
		send(owner, delete("/api/v1/projects/tasks/" + tid), null).andExpect(status().isNoContent());
		send(owner, get("/api/v1/projects/tasks/" + tid), null).andExpect(status().isNotFound());
		assertThat(ids(ok(owner, get("/api/v1/projects/trash"), null), "id")).contains(tid);
		send(owner, post("/api/v1/projects/trash/tasks/" + tid + "/restore"), null).andExpect(status().isNoContent());
		ok(owner, get("/api/v1/projects/tasks/" + tid), null);

		// A deleted project takes its tasks; bringing it back brings them back
		send(owner, delete("/api/v1/projects/" + pid), null).andExpect(status().isNoContent());
		assertThat(ok(staff, get("/api/v1/projects/tasks?mine=true"), null).size()).isZero();
		send(owner, post("/api/v1/projects/trash/projects/" + pid + "/restore"), null).andExpect(status().isNoContent());
		assertThat(ok(staff, get("/api/v1/projects/tasks?mine=true"), null).size()).isEqualTo(1);

		// Only the practice owner can delete for good
		send(owner, delete("/api/v1/projects/" + pid), null).andExpect(status().isNoContent());
		send(manager, delete("/api/v1/projects/trash/projects/" + pid), null).andExpect(status().isForbidden());
		send(owner, delete("/api/v1/projects/trash/projects/" + pid), null).andExpect(status().isNoContent());
		assertThat(ids(ok(owner, get("/api/v1/projects/trash"), null), "id")).doesNotContain(pid);

		// The audit trail kept every step, and can't be changed
		List<String> actions = ids(ok(owner, get("/api/v1/projects/audit"), null), "action");
		assertThat(actions).contains("PROJECT_CREATED", "TASK_CREATED", "PROJECT_ARCHIVED", "TASK_TRASHED", "TASK_RESTORED",
				"PROJECT_TRASHED", "PROJECT_RESTORED", "PROJECT_PURGED");
		send(staff, get("/api/v1/projects/audit"), null).andExpect(status().isForbidden());
		assertThatThrownBy(() -> jdbc.update("update pm_audit set details = 'x' where organization_id = ?", org)).isNotNull();
		assertThatThrownBy(() -> jdbc.update("delete from pm_audit where organization_id = ?", org)).isNotNull();
	}

	@Test
	void viewsOfPatientTasksAreAudited() throws Exception {
		String pid = project(owner, "Records");
		String patient = ok(owner, post("/api/v1/crm/patients"), "{\"firstName\":\"Ana\",\"lastName\":\"Ruiz\"}").get("id").asText();
		String tid = ok(owner, post("/api/v1/projects/" + pid + "/tasks"),
				"{\"title\":\"Fax chart\",\"linkType\":\"PATIENT\",\"linkId\":\"" + patient + "\"}").get("task").get("id").asText();
		ok(staff, get("/api/v1/projects/tasks/" + tid), null);
		JsonNode rows = ok(owner, get("/api/v1/projects/audit?taskId=" + tid), null);
		assertThat(rows).anyMatch(r -> r.get("action").asText().equals("TASK_VIEWED") && r.get("userName").asText().equals("Sam Staff")
				&& r.get("patientLinked").asBoolean());
		// Staff aren't the project lead, so can't read the project's trail
		send(staff, get("/api/v1/projects/audit?projectId=" + pid), null).andExpect(status().isForbidden());
	}

	@Test
	void attachmentsFilesAndLinks() throws Exception {
		String pid = project(owner, "Policies");
		String tid = task(owner, pid, "");
		MockMultipartFile file = new MockMultipartFile("file", "policy.txt", "text/plain", "Wash hands".getBytes());
		JsonNode d = body(mvc.perform(multipart("/api/v1/projects/tasks/" + tid + "/attachments").file(file).cookie(staff.session()))
				.andExpect(status().isCreated()).andReturn());
		String fileId = d.get("attachments").get(0).get("id").asText();
		assertThat(d.get("task").get("attachments").asInt()).isEqualTo(1);
		String content = mvc.perform(get("/api/v1/projects/attachments/" + fileId + "/content").cookie(owner.session()))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(content).isEqualTo("Wash hands");

		d = ok(staff, post("/api/v1/projects/tasks/" + tid + "/links"), "{\"url\":\"example.com/policy\",\"name\":\"Policy page\"}");
		assertThat(d.get("attachments").get(1).get("url").asText()).isEqualTo("https://example.com/policy");
		send(staff, post("/api/v1/projects/tasks/" + tid + "/links"), "{\"url\":\"not a link\"}").andExpect(status().isBadRequest());

		// Someone else's file can only be removed by an editor or lead
		Person other = person(org, "FRONT", "Fran Front");
		send(other, delete("/api/v1/projects/attachments/" + fileId), null).andExpect(status().isForbidden());
		d = ok(owner, delete("/api/v1/projects/attachments/" + fileId), null);
		assertThat(d.get("attachments").size()).isEqualTo(1);
	}

	@Test
	void practiceListsStartWithHealthcareCategories() throws Exception {
		JsonNode list = ok(staff, get("/api/v1/projects/options"), null);
		List<String> categories = new ArrayList<>();
		list.forEach(o -> {
			if (o.get("kind").asText().equals("CATEGORY")) {
				categories.add(o.get("name").asText());
			}
		});
		assertThat(categories).containsExactly("Clinical", "Administrative", "Billing", "Compliance", "Inventory", "Facility", "IT", "HR");
		send(staff, put("/api/v1/projects/options/CATEGORY"), "{\"items\":[]}").andExpect(status().isForbidden());
		send(staff, post("/api/v1/projects/options"), "{\"kind\":\"DEPARTMENT\",\"name\":\"Lab\"}").andExpect(status().isForbidden());
		JsonNode saved = ok(owner, put("/api/v1/projects/options/DEPARTMENT"), "{\"items\":[{\"name\":\"Lab\"},{\"name\":\"Front desk\"}]}");
		String lab = null;
		for (JsonNode o : saved) {
			if (o.get("name").asText().equals("Lab")) {
				lab = o.get("id").asText();
			}
		}
		String pid = project(owner, "Lab move");
		JsonNode d = ok(staff, post("/api/v1/projects/" + pid + "/tasks"), "{\"title\":\"Label samples\",\"departmentId\":\"" + lab + "\"}");
		assertThat(d.get("task").get("departmentId").asText()).isEqualTo(lab);
		// Removing every category doesn't bring the defaults back
		ok(owner, put("/api/v1/projects/options/CATEGORY"), "{\"items\":[]}");
		JsonNode after = ok(owner, get("/api/v1/projects/options"), null);
		assertThat(after).noneMatch(o -> o.get("kind").asText().equals("CATEGORY"));
	}
}
