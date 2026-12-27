package com.crm.crm_backend.operations.application;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Which payer of the practice an insurance name means. Only the same name counts by itself; anything that is only
 * similar is a suggestion for a person, because a wrong "approved" is worse than "not sure".
 */
public final class PayerMatch {

	/** Kinds of cover that need their own approval, even inside one insurance company. */
	enum Line { MEDICARE, ADVANTAGE, MEDICAID, MARKETPLACE, MILITARY, COMMERCIAL }

	record PayerRef(UUID id, String name, String shortName, String type) {
	}

	/** One of: a payer; notOurs (a person said so); or neither, maybe with a suggestion. */
	record Match(PayerRef payer, boolean notOurs, PayerRef suggestion) {
	}

	private static final Set<String> NO_INSURANCE = Set.of("selfpay", "self", "cash", "cashpay", "none", "noinsurance", "uninsured", "na", "nil");
	/** Says there is insurance, but not which. */
	private static final Set<String> NO_NAME = Set.of("other", "unknown", "insurance", "commercial", "ppo", "hmo", "tbd");
	private static final Pattern ADVANTAGE = Pattern.compile("medicare\\s*(advantage|replacement|part\\s*c)|\\bmapd\\b|\\bpart\\s*c\\b|\\bd-?snp\\b|\\bdual\\b");
	private static final Pattern NETWORK = Pattern.compile("\\b(ppo|hmo|epo|pos)\\b");

	private PayerMatch() {
	}

	static String key(String name) {
		return name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
	}

	static boolean noInsurance(String name) {
		String k = key(name);
		return k.isEmpty() || NO_INSURANCE.contains(k);
	}

	static boolean noName(String name) {
		return NO_NAME.contains(key(name));
	}

	static Set<Line> lines(String text) {
		Set<Line> out = EnumSet.noneOf(Line.class);
		if (text == null) {
			return out;
		}
		String t = text.toLowerCase(Locale.ROOT);
		String rest = ADVANTAGE.matcher(t).replaceAll(" ");
		if (!rest.equals(t)) {
			out.add(Line.ADVANTAGE);
		}
		if (rest.contains("medicare")) {
			out.add(Line.MEDICARE);
		}
		if (rest.contains("medicaid") || rest.matches(".*\\b(chip|mco)\\b.*")) {
			out.add(Line.MEDICAID);
		}
		if (rest.contains("marketplace") || rest.contains("obamacare") || rest.matches(".*\\baca\\b.*")) {
			out.add(Line.MARKETPLACE);
		}
		if (rest.contains("tricare") || rest.contains("champva") || rest.contains("military")) {
			out.add(Line.MILITARY);
		}
		if (rest.contains("commercial") || rest.contains("employer")) {
			out.add(Line.COMMERCIAL);
		}
		return out;
	}

	/** Can an approval for {@code approved} cover a patient whose card says {@code patient}? Unknown on either side: yes. */
	static boolean covers(Set<Line> approved, Set<Line> patient) {
		if (approved.isEmpty() || patient.isEmpty()) {
			return true;
		}
		// A private insurer's "Medicare" plan is Medicare Advantage. The other way round it is not.
		return patient.stream().anyMatch(l -> approved.contains(l) || (l == Line.MEDICARE && approved.contains(Line.ADVANTAGE)));
	}

	/** PPO, HMO, EPO, POS. */
	static Set<String> networks(String text) {
		Set<String> out = new TreeSet<>();
		if (text != null) {
			var m = NETWORK.matcher(text.toLowerCase(Locale.ROOT));
			while (m.find()) {
				out.add(m.group(1).toUpperCase(Locale.ROOT));
			}
		}
		return out;
	}

	/** {@code decided}: name key to what a person chose, empty for "not one of our payers". */
	static Match match(String name, List<PayerRef> payers, Map<String, Optional<UUID>> decided) {
		String k = key(name);
		if (k.isEmpty()) {
			return new Match(null, false, null);
		}
		Optional<UUID> choice = decided.get(k);
		if (choice != null) {
			if (choice.isEmpty()) {
				return new Match(null, true, null);
			}
			Optional<PayerRef> chosen = payers.stream().filter(p -> p.id().equals(choice.get())).findFirst();
			if (chosen.isPresent()) {
				return new Match(chosen.get(), false, null);
			}
		}
		if (noName(name)) {
			return new Match(null, false, null);
		}
		List<PayerRef> same = payers.stream().filter(p -> key(p.name()).equals(k) || key(p.shortName()).equals(k)).toList();
		if (same.size() == 1) {
			PayerRef p = same.get(0);
			// "Humana" is only the short name of our Medicare Advantage record: the patient may have another Humana plan
			boolean clear = key(p.name()).equals(k) || covers(lines(name), lines(p.type())) && !lines(name).isEmpty()
					|| lines(p.type()).isEmpty() || lines(p.type()).equals(EnumSet.of(Line.COMMERCIAL));
			return clear ? new Match(p, false, null) : new Match(null, false, p);
		}
		return new Match(null, false, same.isEmpty() ? similar(name, payers) : null);
	}

	private static PayerRef similar(String name, List<PayerRef> payers) {
		Set<Line> lines = lines(name);
		List<String> words = words(name);
		PayerRef best = null;
		int bestScore = 0;
		boolean tie = false;
		for (PayerRef p : payers) {
			if (!covers(lines(p.type()), lines)) {
				continue; // another kind of plan needs its own approval
			}
			int score = Math.max(score(name, words, p.name()), score(name, words, p.shortName()));
			if (score > bestScore) {
				best = p;
				bestScore = score;
				tie = false;
			} else if (score == bestScore && score > 0) {
				tie = true;
			}
		}
		return tie ? null : best;
	}

	private static int score(String name, List<String> words, String payer) {
		List<String> theirs = words(payer);
		if (theirs.isEmpty() || key(payer).length() < 3) {
			return 0;
		}
		// "UnitedHealthcare Medicaid" is not the state's own Medicaid: such a word alone says nothing about the company
		boolean general = lines(theirs.get(0)).contains(Line.MEDICARE) || lines(theirs.get(0)).contains(Line.MEDICAID);
		if (words.containsAll(theirs) && (!general || words.get(0).equals(theirs.get(0)))) {
			return 100 + theirs.size(); // "Aetna Choice POS II" has all of "Aetna"
		}
		String a = key(name);
		String b = key(payer);
		int far = distance(a, b);
		int allowed = Math.min(a.length(), b.length()) >= 5 ? 2 : 0;
		if (far <= allowed) {
			return 90 - far; // a typing mistake: "atena"
		}
		// The same first word, when it says something: "Molina of Texas" and "Molina Healthcare"
		return !words.isEmpty() && words.get(0).length() >= 5 && words.get(0).equals(theirs.get(0)) && !lines(words.get(0)).contains(Line.MEDICARE)
				&& !lines(words.get(0)).contains(Line.MEDICAID) ? 50 : 0;
	}

	private static List<String> words(String text) {
		return text == null ? List.of() : new ArrayList<>(Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")).filter(w -> !w.isEmpty()).toList());
	}

	private static int distance(String a, String b) {
		int[] prev = new int[b.length() + 1];
		for (int j = 0; j <= b.length(); j++) {
			prev[j] = j;
		}
		for (int i = 1; i <= a.length(); i++) {
			int[] row = new int[b.length() + 1];
			row[0] = i;
			for (int j = 1; j <= b.length(); j++) {
				row[j] = Math.min(Math.min(row[j - 1], prev[j]) + 1, prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
			}
			prev = row;
		}
		return prev[b.length()];
	}

	/** "Dr. Ann  Lee, NP" and "ann lee" are the same person. */
	static String person(String name) {
		return Objects.toString(name, "").split(",", 2)[0].replaceFirst("(?i)^\\s*dr\\.?\\s+", "").trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
	}
}
