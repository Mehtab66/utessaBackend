package com.crm.crm_backend.calendar.application;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.crm.crm_backend.shared.net.SystemTrust;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Turns a meeting transcript into a summary, decisions and action items with Claude (phase 7). Uses the same
 * {@code assistant.api-key} / {@code assistant.model} as the Utessa assistant. The transcript is sent once per meeting
 * and is not stored by the AI call; the practice must have confirmed a BAA with the AI provider first.
 */
@Component
public class MeetingSummarizer {

	/** Long meetings are cut to this many characters (about 2 hours of speech). */
	static final int MAX_TRANSCRIPT = 120_000;
	private static final ObjectMapper JSON = new ObjectMapper();

	public record Item(String title, String owner, LocalDate dueDate) {
	}

	public record Result(String summary, List<String> decisions, List<Item> actionItems, String model) {
	}

	/** The AI could not make notes (no key, network, or an answer that could not be read). */
	public static class SummaryException extends RuntimeException {
		public SummaryException(String message) {
			super(message);
		}
	}

	private final AnthropicClient client;
	private final String model;

	public MeetingSummarizer(@Value("${assistant.api-key:}") String apiKey,
			@Value("${assistant.model:claude-opus-5-5}") String model) {
		this.model = model;
		this.client = apiKey == null || apiKey.isBlank() ? null
				: AnthropicOkHttpClient.builder()
						.apiKey(apiKey.trim())
						.sslSocketFactory(SystemTrust.sslContext().getSocketFactory())
						.trustManager(SystemTrust.trustManager())
						.timeout(Duration.ofSeconds(120))
						.build();
	}

	/** True when an AI key is set on the server. */
	public boolean configured() {
		return client != null;
	}

	public Result summarize(String title, LocalDate day, String transcript) {
		if (client == null) {
			throw new SummaryException("AI isn't set up on the server (no AI key).");
		}
		String text = transcript.length() > MAX_TRANSCRIPT ? transcript.substring(0, MAX_TRANSCRIPT) + "\n[transcript cut]" : transcript;
		String prompt = """
				You write meeting notes for a healthcare practice. Below is the transcript of an internal meeting \
				("%s", held %s). Write notes in plain, simple English.

				Answer with JSON only, no other text, in exactly this shape:
				{"summary": "3 to 6 short sentences", "decisions": ["..."], \
				"actionItems": [{"title": "what to do, starting with a verb", "owner": "person's name as said in the meeting, or null", "dueDate": "YYYY-MM-DD or null"}]}

				Rules: only use what was said; never invent names, dates or facts. Leave out small talk. \
				If a due date is said relative to the meeting ("by Friday"), turn it into a date. \
				Use empty lists when there are no decisions or action items.

				Transcript:
				%s
				""".formatted(title == null ? "Meeting" : title.replace('"', '\''), day, text);
		String answer;
		try {
			Message msg = client.messages().create(MessageCreateParams.builder()
					.model(model)
					.maxTokens(2000L)
					.addUserMessage(prompt)
					.build());
			answer = msg.content().stream().flatMap(b -> b.text().stream()).map(tb -> tb.text())
					.collect(Collectors.joining("\n")).trim();
		} catch (Exception ex) {
			throw new SummaryException("The AI could not be reached: " + ex.getMessage());
		}
		return parse(answer, model);
	}

	/** Reads the AI's JSON answer (a code fence around it is allowed). */
	static Result parse(String answer, String model) {
		String body = answer == null ? "" : answer.trim();
		int start = body.indexOf('{');
		int end = body.lastIndexOf('}');
		if (start < 0 || end <= start) {
			throw new SummaryException("The AI answer could not be read.");
		}
		JsonNode root;
		try {
			root = JSON.readTree(body.substring(start, end + 1));
		} catch (Exception ex) {
			throw new SummaryException("The AI answer could not be read.");
		}
		String summary = root.path("summary").asText("").strip();
		List<String> decisions = new ArrayList<>();
		for (JsonNode d : root.path("decisions")) {
			String v = d.asText("").strip();
			if (!v.isEmpty() && decisions.size() < 50) {
				decisions.add(cut(v, 1000));
			}
		}
		List<Item> items = new ArrayList<>();
		for (JsonNode a : root.path("actionItems")) {
			String t = a.path("title").asText("").strip();
			if (t.isEmpty() || items.size() >= 50) {
				continue;
			}
			String owner = a.path("owner").isNull() ? null : a.path("owner").asText("").strip();
			LocalDate due = null;
			try {
				String d = a.path("dueDate").isNull() ? "" : a.path("dueDate").asText("");
				due = d.isBlank() ? null : LocalDate.parse(d.strip());
			} catch (Exception ex) {
				due = null;
			}
			items.add(new Item(cut(t, 300), owner == null || owner.isEmpty() ? null : cut(owner, 150), due));
		}
		if (summary.isEmpty() && decisions.isEmpty() && items.isEmpty()) {
			throw new SummaryException("The AI returned empty notes.");
		}
		return new Result(cut(summary, 8000), decisions, items, model);
	}

	private static String cut(String v, int max) {
		return v.length() > max ? v.substring(0, max) : v;
	}
}
