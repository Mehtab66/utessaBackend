package com.crm.crm_backend.operations.application;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.crm.crm_backend.jobs.application.JobRun;
import com.crm.crm_backend.jobs.application.ScheduledJob;

/**
 * Keeps a copy of the two public federal exclusion lists: OIG (health care programs) and SAM.gov (all agencies). The
 * whole lists are downloaded, so no name of a provider or staff member is ever sent anywhere. Only people are kept,
 * not companies.
 */
@Component
public class ExclusionLists {

	public static final String OIG = "OIG";
	public static final String SAM = "SAM";

	private static final Logger log = LoggerFactory.getLogger(ExclusionLists.class);
	private static final ZoneId EASTERN = ZoneId.of("America/New_York");
	private static final DateTimeFormatter US = DateTimeFormatter.ofPattern("MM/dd/yyyy");
	/** A real list has far more people. Less means a broken file, and the old copy stays. */
	private static final int LEAST = 10_000;
	private static final Set<String> SUFFIXES = Set.of("JR", "SR", "II", "III", "IV");
	private static final Pattern NPI = Pattern.compile("(?<!\\d)[12]\\d{9}(?!\\d)");
	private static final Pattern DAY_IN_NAME = Pattern.compile("_(\\d{2})(\\d{3})\\.(?:ZIP|CSV)", Pattern.CASE_INSENSITIVE);

	public record ListStatus(String source, LocalDate listDate, int entries, Instant loadedAt, Instant checkedAt, String error, boolean setUp) {
	}

	/** One excluded person. */
	public record Entry(String key, String first, String middle, String last, String name, String npi, LocalDate bornOn, String city, String state,
			String agency, String reason, LocalDate excludedOn) {
	}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final String oigUrl;
	private final String samUrl;
	private final String samKey;
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();

	public ExclusionLists(JdbcTemplate jdbc, PlatformTransactionManager tm,
			@Value("${exclusions.oig-url:https://oig.hhs.gov/exclusions/downloadables/UPDATED.csv}") String oigUrl,
			@Value("${exclusions.sam-url:https://api.sam.gov/data-services/v1/extracts}") String samUrl,
			@Value("${exclusions.sam-api-key:}") String samKey) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(tm);
		this.oigUrl = oigUrl;
		this.samUrl = samUrl;
		this.samKey = samKey == null ? "" : samKey.trim();
	}

	/* ── Downloading ────────────────────────────────────────────────── */

	@ScheduledJob(key = "exclusion-lists", name = "Exclusion lists (OIG and SAM.gov)", group = "Operations", every = "21600000",
			about = "Every 6 hours: downloads the federal exclusion lists when there is a new one. SAM.gov needs its own key.")
	public void refresh() {
		load(OIG, this::downloadOig);
		if (!samKey.isEmpty()) {
			load(SAM, this::downloadSam);
		}
	}

	private interface Download {
		void run() throws IOException, InterruptedException;
	}

	private void load(String source, Download download) {
		try {
			download.run();
			jdbc.update("UPDATE exclusion_lists SET checked_at = NOW(), error = NULL, failed_since = NULL WHERE source = ?", source);
			JobRun.ok(1);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		} catch (IOException | RuntimeException ex) {
			// The address of SAM.gov holds the key, so only our own messages are kept
			String why = ex instanceof ListProblem ? ex.getMessage() : "The list could not be downloaded.";
			log.warn("Exclusion list {} was not loaded: {} ({})", source, why, ex.getClass().getSimpleName());
			jdbc.update("UPDATE exclusion_lists SET error = ?, failed_since = COALESCE(failed_since, NOW()) WHERE source = ?", why, source);
			JobRun.failed(ex);
		}
	}

	private static final class ListProblem extends RuntimeException {
		ListProblem(String message) {
			super(message);
		}
	}

	private void downloadOig() throws IOException, InterruptedException {
		String known = jdbc.queryForObject("SELECT last_modified FROM exclusion_lists WHERE source = ?", String.class, OIG);
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(oigUrl)).timeout(Duration.ofMinutes(3)).GET();
		if (known != null) {
			request.header("If-Modified-Since", known);
		}
		Path file = Files.createTempFile("exclusions", ".csv");
		try {
			HttpResponse<Path> res = fetch(request.build(), file);
			String modified = res.headers().firstValue("Last-Modified").orElse(null);
			if (res.statusCode() == 304 || res.statusCode() == 200 && modified != null && modified.equals(known)) {
				return;
			}
			if (res.statusCode() != 200) {
				throw new ListProblem("OIG answered with an error (" + res.statusCode() + ").");
			}
			LocalDate day = modified == null ? LocalDate.now(EASTERN)
					: ZonedDateTime.parse(modified, DateTimeFormatter.RFC_1123_DATE_TIME).withZoneSameInstant(EASTERN).toLocalDate();
			try (Reader in = Files.newBufferedReader(file)) {
				replace(OIG, in, day, LEAST);
			}
			jdbc.update("UPDATE exclusion_lists SET last_modified = ? WHERE source = ?", modified, OIG);
		} finally {
			Files.deleteIfExists(file);
		}
	}

	/** SAM.gov allows a normal account only 10 downloads a day, so one a day is enough. */
	private void downloadSam() throws IOException, InterruptedException {
		if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT COALESCE(loaded_at > NOW() - INTERVAL '20 hours', FALSE) FROM exclusion_lists WHERE source = ?", Boolean.class, SAM))) {
			return;
		}
		URI address = URI.create(samUrl + "?fileType=EXCLUSION&api_key=" + URLEncoder.encode(samKey, StandardCharsets.UTF_8));
		Path file = Files.createTempFile("exclusions", ".zip");
		try {
			HttpResponse<Path> res = fetch(HttpRequest.newBuilder(address).timeout(Duration.ofMinutes(5)).GET().build(), file);
			if (res.statusCode() == 401 || res.statusCode() == 403) {
				throw new ListProblem("SAM.gov did not accept the key. It may have expired.");
			}
			if (res.statusCode() == 429) {
				throw new ListProblem("SAM.gov's daily limit is reached.");
			}
			if (res.statusCode() != 200) {
				throw new ListProblem("SAM.gov answered with an error (" + res.statusCode() + ").");
			}
			try (InputStream in = Files.newInputStream(file)) {
				loadSamZip(in, LEAST);
			}
		} finally {
			Files.deleteIfExists(file);
		}
	}

	/** Downloads to a file. The time limit is for the whole download, so a stuck one can't hold the job. */
	private HttpResponse<Path> fetch(HttpRequest request, Path file) throws IOException, InterruptedException {
		CompletableFuture<HttpResponse<Path>> call = http.sendAsync(request, HttpResponse.BodyHandlers.ofFile(file));
		try {
			return call.get(20, TimeUnit.MINUTES);
		} catch (TimeoutException ex) {
			call.cancel(true);
			throw new ListProblem("The download took too long.");
		} catch (ExecutionException ex) {
			// Without the cause, which could name the address and with it the key
			throw new IOException("Download failed: " + ex.getCause().getClass().getSimpleName());
		}
	}

	void loadSamZip(InputStream body, int least) throws IOException {
		try (ZipInputStream zip = new ZipInputStream(body)) {
			for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
				if (e.getName().toUpperCase(Locale.ROOT).endsWith(".CSV")) {
					Matcher m = DAY_IN_NAME.matcher(e.getName());
					LocalDate day = m.find() ? LocalDate.ofYearDay(2000 + Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))) : LocalDate.now(EASTERN);
					replace(SAM, new InputStreamReader(zip, StandardCharsets.UTF_8), day, least);
					return;
				}
			}
		}
		throw new ListProblem("SAM.gov did not send a list.");
	}

	/* ── Reading and saving ─────────────────────────────────────────── */

	/** Puts a new file in the place of the old one, all together or not at all. */
	public void replace(String source, Reader file, LocalDate day, int least) throws IOException {
		Map<String, Entry> entries = read(source, new BufferedReader(file), day);
		Integer before = jdbc.queryForObject("SELECT entries FROM exclusion_lists WHERE source = ?", Integer.class, source);
		if (entries.size() < Math.max(least, before == null ? 0 : before * 4 / 5)) {
			throw new ListProblem("The new list looks incomplete, so the last one is still used.");
		}
		tx.executeWithoutResult(s -> {
			jdbc.update("DELETE FROM exclusion_entries WHERE source = ?", source);
			jdbc.batchUpdate("""
					INSERT INTO exclusion_entries (source, entry_key, first_name, middle_name, last_name, last_parts, display_name, npi, born_on, city, state, agency, reason, excluded_on)
					VALUES (?, ?, ?, ?, ?, ?::text[], ?, ?, ?, ?, ?, ?, ?, ?)
					""", entries.values(), 1000, (ps, e) -> {
				ps.setString(1, source);
				ps.setString(2, e.key());
				ps.setString(3, letters(e.first()));
				ps.setString(4, letters(e.middle()));
				ps.setString(5, lastKey(e.last()));
				ps.setString(6, array(lastParts(e.last())));
				ps.setString(7, e.name());
				ps.setString(8, e.npi());
				ps.setDate(9, e.bornOn() == null ? null : Date.valueOf(e.bornOn()));
				ps.setString(10, e.city());
				ps.setString(11, e.state());
				ps.setString(12, e.agency());
				ps.setString(13, e.reason());
				ps.setDate(14, e.excludedOn() == null ? null : Date.valueOf(e.excludedOn()));
			});
			jdbc.update("UPDATE exclusion_lists SET list_date = ?, entries = ?, loaded_at = NOW(), checked_at = NOW(), error = NULL, failed_since = NULL WHERE source = ?",
					Date.valueOf(day), entries.size(), source);
		});
	}

	private static Map<String, Entry> read(String source, Reader file, LocalDate day) throws IOException {
		List<String> header = row(file);
		Map<String, Integer> at = new HashMap<>();
		for (int i = 0; header != null && i < header.size(); i++) {
			at.putIfAbsent(letters(header.get(i)) + header.get(i).replaceAll("\\D", ""), i);
		}
		boolean oig = OIG.equals(source);
		for (String need : oig ? List.of("LASTNAME", "FIRSTNAME", "NPI", "DOB", "EXCLDATE") : List.of("CLASSIFICATION", "FIRST", "LAST", "EXCLUDINGAGENCY", "NPI")) {
			if (!at.containsKey(need)) {
				throw new ListProblem("The list has a new layout that Utessa can't read yet.");
			}
		}
		Map<String, Entry> out = new HashMap<>();
		for (List<String> r = row(file); r != null; r = row(file)) {
			List<String> line = r;
			java.util.function.Function<String, String> get = name -> {
				Integer i = at.get(name);
				String v = i == null || i >= line.size() ? null : line.get(i).trim();
				return v == null || v.isEmpty() ? null : v;
			};
			String first = get.apply(oig ? "FIRSTNAME" : "FIRST");
			String middle = get.apply(oig ? "MIDNAME" : "MIDDLE");
			String last = get.apply(oig ? "LASTNAME" : "LAST");
			if (first == null || last == null || letters(last).isEmpty() || !oig && !"Individual".equalsIgnoreCase(get.apply("CLASSIFICATION"))) {
				continue;
			}
			LocalDate ends = oig ? null : date(get.apply("TERMINATIONDATE"));
			LocalDate reinstated = oig ? date(get.apply("REINDATE")) : null;
			if (ends != null && ends.isBefore(day) || reinstated != null && !reinstated.isAfter(day)) {
				continue;
			}
			Matcher npi = NPI.matcher(get.apply("NPI") == null ? "" : get.apply("NPI"));
			String number = npi.find() ? npi.group() : null;
			LocalDate born = oig ? date(get.apply("DOB")) : null;
			LocalDate since = date(get.apply(oig ? "EXCLDATE" : "ACTIVEDATE"));
			String agency = oig ? "HHS" : get.apply("EXCLUDINGAGENCY");
			String reason = get.apply(oig ? "EXCLTYPE" : "EXCLUSIONTYPE");
			String name = String.join(" ", java.util.stream.Stream.of(first, middle, last).filter(java.util.Objects::nonNull).toList());
			String key = UUID.nameUUIDFromBytes(String.join("|", source, name.toUpperCase(Locale.ROOT), String.valueOf(number), String.valueOf(born), String.valueOf(agency),
					String.valueOf(reason), String.valueOf(since)).getBytes(StandardCharsets.UTF_8)).toString();
			out.put(key, new Entry(key, first, middle, last, name, number, born, get.apply("CITY"), get.apply(oig ? "STATE" : "STATEPROVINCE"), agency, reason, since));
		}
		return out;
	}

	/** One line of a CSV file, or null at the end. Text in quotes may hold commas, quotes and line breaks. */
	static List<String> row(Reader in) throws IOException {
		int c = in.read();
		if (c < 0) {
			return null;
		}
		List<String> out = new ArrayList<>();
		StringBuilder cell = new StringBuilder();
		boolean quoted = false;
		for (;; c = in.read()) {
			if (quoted) {
				if (c < 0) {
					throw new ListProblem("The list ended too early.");
				}
				if (c != '"') {
					cell.append((char) c);
					continue;
				}
				c = in.read();
				if (c == '"') {
					cell.append('"');
					continue;
				}
				quoted = false;
			}
			if (c == '"') {
				quoted = true;
			} else if (c == ',') {
				out.add(cell.toString());
				cell.setLength(0);
			} else if (c < 0 || c == '\n') {
				out.add(cell.toString());
				return out;
			} else if (c != '\r' && c != '\uFEFF') {
				cell.append((char) c);
			}
		}
	}

	private static LocalDate date(String v) {
		try {
			return v == null || v.startsWith("0000") ? null : v.contains("/") ? LocalDate.parse(v, US) : LocalDate.parse(v, DateTimeFormatter.BASIC_ISO_DATE);
		} catch (RuntimeException ex) {
			// "Indefinite"
			return null;
		}
	}

	/* ── Names ──────────────────────────────────────────────────────── */

	/** "O'Brién" → "OBRIEN". */
	static String letters(String v) {
		return v == null ? "" : Normalizer.normalize(v, Normalizer.Form.NFD).toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "");
	}

	private static List<String> words(String last) {
		List<String> out = new ArrayList<>();
		for (String w : (last == null ? "" : last).split("[\\s,-]+")) {
			String l = letters(w);
			if (!l.isEmpty() && !(SUFFIXES.contains(l) && !out.isEmpty())) {
				out.add(l);
			}
		}
		return out;
	}

	/** The whole last name without "Jr." and the like. */
	static String lastKey(String last) {
		return String.join("", words(last));
	}

	/** "Smith-Jones" → SMITHJONES, SMITH and JONES, so a person listed under one of them is found too. */
	static Set<String> lastParts(String last) {
		Set<String> out = new LinkedHashSet<>(List.of(lastKey(last)));
		words(last).stream().filter(w -> w.length() > 2).forEach(out::add);
		return out;
	}

	private static String array(Set<String> lettersOnly) {
		return "{" + String.join(",", lettersOnly) + "}";
	}

	/* ── Looking up ─────────────────────────────────────────────────── */

	/** Everyone on the list with this NPI or a part of this last name. The caller decides who could be the same person. */
	List<Entry> candidates(String source, String npi, String last) {
		return jdbc.query("SELECT * FROM exclusion_entries WHERE source = ? AND (npi = ? OR last_parts && ?::text[])",
				(rs, i) -> new Entry(rs.getString("entry_key"), rs.getString("first_name"), rs.getString("middle_name"), rs.getString("last_name"),
						rs.getString("display_name"), rs.getString("npi"), rs.getObject("born_on", LocalDate.class), rs.getString("city"), rs.getString("state"),
						rs.getString("agency"), rs.getString("reason"), rs.getObject("excluded_on", LocalDate.class)),
				source, npi, array(lastParts(last)));
	}

	public List<ListStatus> status() {
		return jdbc.query("SELECT * FROM exclusion_lists ORDER BY source",
				(rs, i) -> new ListStatus(rs.getString("source"), rs.getObject("list_date", LocalDate.class), rs.getInt("entries"), instant(rs.getTimestamp("loaded_at")),
						instant(rs.getTimestamp("checked_at")), rs.getString("error"), OIG.equals(rs.getString("source")) || !samKey.isEmpty()));
	}

	private static Instant instant(Timestamp t) {
		return t == null ? null : t.toInstant();
	}
}
