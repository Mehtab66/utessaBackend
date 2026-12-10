package com.crm.crm_backend.timeclock.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** Times written for people (alerts and emails), in the practice's time zone. */
final class TimeText {

	private static final DateTimeFormatter DAY_TIME = DateTimeFormatter.ofPattern("EEE MMM d, h:mm a");
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a");

	private TimeText() {
	}

	static String at(Instant t, ZoneId zone) {
		return DAY_TIME.format(t.atZone(zone));
	}

	static String time(Instant t, ZoneId zone) {
		return TIME.format(t.atZone(zone));
	}

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d");

	/** "Dec 1 – Dec 14". */
	static String range(LocalDate a, LocalDate b) {
		return DAY.format(a) + " – " + DAY.format(b);
	}

	static String span(Instant a, Instant b, ZoneId zone) {
		return at(a, zone) + " – " + time(b, zone);
	}
}
