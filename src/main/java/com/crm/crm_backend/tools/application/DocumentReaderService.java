package com.crm.crm_backend.tools.application;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;

import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * AI Document reader: reads a PDF or a photo (referral, EOB, denial, lab order, contract, license…) and
 * says what it is, the key facts and dates, and what to do next. Nothing is stored: the file goes to the
 * AI once and the answer goes back to the person who uploaded it.
 */
@Service
public class DocumentReaderService {

	static final int MAX_BYTES = 10 * 1024 * 1024;
	private static final ObjectMapper JSON = new ObjectMapper();

	public record Fact(String label, String value) {
	}

	public record KeyDate(String label, LocalDate date) {
	}

	public record Action(String title, LocalDate dueDate, String why) {
	}

	public record Reading(String docType, String title, String summary, List<Fact> facts, List<KeyDate> dates,
			List<Action> actions, List<String> warnings, String answer, boolean containsPatientInfo) {
	}

	private static final String SYSTEM = """
			You read documents for a US healthcare practice's front office and billing staff and explain them in \
			plain, simple English. Only report what the document says. Never guess missing values. Dates must come \
			from the document.""";

	private final AiClient ai;

	public DocumentReaderService(AiClient ai) {
		this.ai = ai;
	}

	public Reading read(UserPrincipal p, byte[] bytes, String question) {
		if (bytes == null || bytes.length == 0) {
			throw ApiException.badRequest("Choose a file.");
		}
		if (bytes.length > MAX_BYTES) {
			throw ApiException.badRequest("The file is too big (10 MB at most).");
		}
		String type = sniff(bytes);
		if (type == null) {
			throw ApiException.badRequest("Upload a PDF, JPG, PNG or WebP file.");
		}
		String q = question == null ? "" : question.strip();
		if (q.length() > 1000) {
			throw ApiException.badRequest("The question is too long.");
		}
		String prompt = """
				Read the attached document. Answer with JSON only, no other text, in exactly this shape:
				{"docType": "short type, for example Referral, EOB, Claim denial, Prior authorization decision, Lab order, \
				Lab result, Insurance card, Medical records request, Contract, License or certificate, Invoice, Letter, Other",
				"title": "a short title naming who or what it is about",
				"summary": "3 to 5 short sentences in plain English: what it is, who sent it, what it says",
				"facts": [{"label": "for example Patient, Date of birth, Member ID, Claim number, Amount billed, Amount paid, \
				Denial reason, Ordering provider, NPI, CPT code, ICD-10 code", "value": "exactly as written"}],
				"dates": [{"label": "what the date is, for example Appeal deadline, Date of service, Expires", "date": "YYYY-MM-DD"}],
				"actions": [{"title": "next step for the practice, starting with a verb", "dueDate": "YYYY-MM-DD or null", \
				"why": "one short reason"}],
				"warnings": ["urgent or unusual things: deadlines within 30 days, missing signatures, denied items, expired items, \
				amounts that don't add up"],
				"answer": "answer to the person's question, or null if there is no question",
				"containsPatientInfo": true or false}
				Use empty lists when there is nothing. Keep 'facts' to the 15 most useful. If the document can't be read, \
				say so in the summary and leave the lists empty.
				""" + (q.isEmpty() ? "" : "\nThe person's question: " + q);
		String answer = ai.ask(p.organizationId(), SYSTEM, prompt, new AiClient.Attachment(type, bytes), 3000);
		return parse(answer);
	}

	/** Reads the AI's JSON answer (a code fence around it is allowed). */
	static Reading parse(String answer) {
		String body = answer == null ? "" : answer.trim();
		int start = body.indexOf('{');
		int end = body.lastIndexOf('}');
		JsonNode root;
		try {
			root = JSON.readTree(body.substring(start, end + 1));
		} catch (Exception ex) {
			throw ApiException.badRequest("The AI answer could not be read. Try again.");
		}
		List<Fact> facts = new ArrayList<>();
		for (JsonNode f : root.path("facts")) {
			String l = text(f.path("label"), 100);
			String v = text(f.path("value"), 500);
			if (l != null && v != null && facts.size() < 20) {
				facts.add(new Fact(l, v));
			}
		}
		List<KeyDate> dates = new ArrayList<>();
		for (JsonNode d : root.path("dates")) {
			LocalDate day = date(d.path("date"));
			String l = text(d.path("label"), 100);
			if (day != null && l != null && dates.size() < 15) {
				dates.add(new KeyDate(l, day));
			}
		}
		List<Action> actions = new ArrayList<>();
		for (JsonNode a : root.path("actions")) {
			String t = text(a.path("title"), 250);
			if (t != null && actions.size() < 10) {
				actions.add(new Action(t, date(a.path("dueDate")), text(a.path("why"), 300)));
			}
		}
		List<String> warnings = new ArrayList<>();
		for (JsonNode w : root.path("warnings")) {
			String t = text(w, 300);
			if (t != null && warnings.size() < 10) {
				warnings.add(t);
			}
		}
		String summary = text(root.path("summary"), 3000);
		if (summary == null) {
			throw ApiException.badRequest("The AI couldn't read this document. Try a clearer copy.");
		}
		return new Reading(text(root.path("docType"), 80), text(root.path("title"), 200), summary, facts, dates, actions, warnings,
				text(root.path("answer"), 3000), root.path("containsPatientInfo").asBoolean(true));
	}

	/** The file type from its first bytes, never from its name. */
	static String sniff(byte[] b) {
		if (b.length > 4 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F') {
			return "application/pdf";
		}
		if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
			return "image/jpeg";
		}
		if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
			return "image/png";
		}
		if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
			return "image/webp";
		}
		return null;
	}

	private static String text(JsonNode n, int max) {
		if (n == null || n.isNull() || n.isMissingNode()) {
			return null;
		}
		String s = n.asText("").strip();
		if (s.isEmpty() || "null".equalsIgnoreCase(s)) {
			return null;
		}
		return s.length() > max ? s.substring(0, max) : s;
	}

	private static LocalDate date(JsonNode n) {
		String s = text(n, 20);
		try {
			return s == null ? null : LocalDate.parse(s);
		} catch (Exception ex) {
			return null;
		}
	}
}
