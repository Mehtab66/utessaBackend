package com.crm.crm_backend.crm.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

/** Reads the insurer's FHIR answers about a prior authorization (Da Vinci CRD, DTR and PAS). */
public final class PriorAuthAnswers {

	private PriorAuthAnswers() {
	}

	/** type: YES_NO, CHOICE, DATE, NUMBER or TEXT. value: what the insurer already filled in, or null. */
	public record Ask(String id, String text, String type, boolean required, List<String> options, String value) {
	}

	record Result(String status, String message, String number) {
	}

	/** CRD: is an authorization needed? Only a clear answer counts; anything else is UNCLEAR. */
	static Result need(JsonNode n) {
		boolean needed = false;
		boolean free = false;
		boolean notCovered = false;
		for (JsonNode action : n.path("systemActions")) {
			for (JsonNode ext : action.path("resource").path("extension")) {
				if (!ends(ext, "ext-coverage-information")) {
					continue;
				}
				String covered = "";
				String auth = "";
				for (JsonNode x : ext.path("extension")) {
					covered = ends(x, "covered") ? x.path("valueCode").asText() : covered;
					auth = ends(x, "pa-needed") ? x.path("valueCode").asText() : auth;
				}
				notCovered |= "not-covered".equals(covered);
				needed |= "auth-needed".equals(auth);
				free |= "covered".equals(covered) && Set.of("no-auth", "satisfied").contains(auth);
			}
		}
		Set<String> words = new LinkedHashSet<>();
		for (JsonNode card : n.path("cards")) {
			words.add(card.path("detail").asText(card.path("summary").asText()));
		}
		words.remove("");
		String status = notCovered ? "NOT_COVERED" : needed ? "NEEDED" : free ? "NOT_NEEDED" : "UNCLEAR";
		return new Result(status, words.isEmpty() ? null : String.join(" ", words), null);
	}

	/** DTR: the insurer's questions, with the answers it already filled in. */
	static List<Ask> questions(JsonNode bundle) {
		Map<String, List<String>> sets = new HashMap<>();
		Map<String, String> filled = new HashMap<>();
		for (JsonNode r : resources(bundle)) {
			if (is(r, "ValueSet")) {
				valueSet(r, sets);
			} else if (is(r, "Questionnaire")) {
				for (JsonNode inside : r.path("contained")) {
					if (is(inside, "ValueSet")) {
						valueSet(inside, sets);
					}
				}
			} else if (is(r, "QuestionnaireResponse")) {
				filled(r.path("item"), filled);
			}
		}
		List<Ask> out = new ArrayList<>();
		for (JsonNode r : resources(bundle)) {
			if (is(r, "Questionnaire")) {
				ask(r.path("item"), sets, filled, out);
			}
		}
		return out;
	}

	private static void valueSet(JsonNode r, Map<String, List<String>> sets) {
		List<String> options = new ArrayList<>();
		for (JsonNode c : r.path("expansion").path("contains")) {
			options.add(c.path("display").asText(c.path("code").asText()));
		}
		if (options.isEmpty()) {
			for (JsonNode part : r.path("compose").path("include")) {
				for (JsonNode c : part.path("concept")) {
					options.add(c.path("display").asText(c.path("code").asText()));
				}
			}
		}
		sets.put("#" + r.path("id").asText(), options);
		sets.put("ValueSet/" + r.path("id").asText(), options);
		if (r.hasNonNull("url")) {
			sets.put(r.path("url").asText(), options);
		}
	}

	private static void filled(JsonNode items, Map<String, String> out) {
		for (JsonNode i : items) {
			String v = value(i.path("answer").path(0));
			if (v != null) {
				out.put(i.path("linkId").asText(), v);
			}
			filled(i.path("item"), out);
			filled(i.path("answer").path(0).path("item"), out);
		}
	}

	private static void ask(JsonNode items, Map<String, List<String>> sets, Map<String, String> filled, List<Ask> out) {
		for (JsonNode i : items) {
			String id = i.path("linkId").asText();
			String type = i.path("type").asText();
			if (!Set.of("group", "display").contains(type)) {
				List<String> options = new ArrayList<>();
				for (JsonNode o : i.path("answerOption")) {
					String v = value(o);
					if (v != null) {
						options.add(v);
					}
				}
				if (options.isEmpty()) {
					options.addAll(sets.getOrDefault(i.path("answerValueSet").asText().replaceAll("\\|.*", ""), List.of()));
				}
				String kind = switch (type) {
					case "boolean" -> "YES_NO";
					case "date" -> "DATE";
					case "integer", "decimal" -> "NUMBER";
					default -> options.isEmpty() ? "TEXT" : "CHOICE";
				};
				// A question that depends on another answer is shown, but may stay empty
				boolean required = i.path("required").asBoolean() && !i.has("enableWhen");
				out.add(new Ask(id, i.path("text").asText(id), kind, required, "CHOICE".equals(kind) ? options : List.of(), filled.get(id)));
			}
			ask(i.path("item"), sets, filled, out);
		}
	}

	/** The value[x] of an answer or an option, as text. */
	private static String value(JsonNode n) {
		for (Map.Entry<String, JsonNode> e : n.properties()) {
			if (e.getKey().startsWith("value")) {
				JsonNode v = e.getValue();
				String text = v.isValueNode() ? v.asText() : v.path("display").asText(v.path("code").asText(v.path("value").asText()));
				return text.isEmpty() ? null : "true".equals(text) ? "Yes" : "false".equals(text) ? "No" : text;
			}
		}
		return null;
	}

	/** PAS: the decision. Null when there is no answer about a request in it. */
	static Result decision(JsonNode bundle) {
		for (JsonNode r : resources(bundle)) {
			if (is(r, "ClaimResponse")) {
				return decisionOf(r);
			}
		}
		return null;
	}

	private static Result decisionOf(JsonNode r) {
		Set<String> codes = new LinkedHashSet<>();
		String number = null;
		for (JsonNode item : r.path("item")) {
			for (JsonNode adj : item.path("adjudication")) {
				for (JsonNode ext : adj.path("extension")) {
					// Availity's samples put the number inside the review action or next to it
					number = ends(ext, "extension-authorizationNumber") ? ext.path("valueString").asText() : number;
					if (ends(ext, "extension-reviewAction")) {
						for (JsonNode x : ext.path("extension")) {
							number = ends(x, "extension-authorizationNumber") ? x.path("valueString").asText() : number;
							if (ends(x, "extension-reviewActionCode")) {
								codes.add(x.path("valueCodeableConcept").path("coding").path(0).path("code").asText());
							}
						}
					}
				}
			}
		}
		if (number == null || number.isEmpty()) {
			number = r.path("preAuthRef").asText("");
		}
		if (number.isEmpty()) {
			for (JsonNode ext : r.path("extension")) {
				number = ends(ext, "extension-administrationReferenceNumber") ? ext.path("valueString").asText() : number;
			}
		}
		String status;
		if (codes.contains("A4") || codes.isEmpty() && "queued".equals(r.path("outcome").asText())) {
			status = "PENDING";
		} else if (codes.equals(Set.of("A1"))) {
			status = "APPROVED";
		} else if (codes.equals(Set.of("A3"))) {
			status = "DENIED";
		} else if (codes.equals(Set.of("NA"))) {
			status = "NOT_NEEDED";
		} else if (Set.of("A1", "A2", "A3", "A6").containsAll(codes) && !codes.isEmpty()) {
			status = "PARTIAL"; // certified in part or with changes
		} else {
			status = "UNCLEAR";
		}
		String words = r.path("disposition").asText("");
		return new Result(status, words.isEmpty() ? null : words, number.isEmpty() ? null : number);
	}

	/** What an OperationOutcome says went wrong, or null. */
	static String problem(JsonNode n) {
		if (n == null) {
			return null;
		}
		for (JsonNode i : n.path("issue")) {
			String text = i.path("diagnostics").asText(i.path("details").path("text").asText());
			if (!text.isEmpty()) {
				return text;
			}
		}
		return null;
	}

	private static List<JsonNode> resources(JsonNode bundle) {
		List<JsonNode> out = new ArrayList<>();
		// DTR may wrap its bundle in Parameters
		for (JsonNode p : bundle.path("parameter")) {
			out.addAll(resources(p.path("resource")));
		}
		for (JsonNode e : bundle.path("entry")) {
			out.add(e.path("resource"));
		}
		return out;
	}

	private static boolean is(JsonNode r, String type) {
		return type.equals(r.path("resourceType").asText());
	}

	private static boolean ends(JsonNode ext, String name) {
		String url = ext.path("url").asText();
		return url.equals(name) || url.endsWith("/" + name);
	}
}
