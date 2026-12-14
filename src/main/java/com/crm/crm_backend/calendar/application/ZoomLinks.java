package com.crm.crm_backend.calendar.application;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zoom join links in invite text. Utessa adds a short block at the end of the meeting details; on sync any Zoom
 * link in the location or details (also from the Zoom add-on for Google or Outlook) is shown as the meeting's link.
 */
public final class ZoomLinks {

	/** The first line of the block Utessa adds. */
	public static final String MARKER = "Join Zoom meeting:";
	/** https://zoom.us/j/123…, https://us02web.zoom.us/j/123…?pwd=…, also /w/ (webinar) and /my/ (personal room). */
	private static final Pattern LINK = Pattern.compile("https://(?:[a-z0-9-]+\\.)?zoom\\.us/(?:j|w|my)/[A-Za-z0-9._-]+(?:\\?[A-Za-z0-9=&._%-]+)?");
	private static final Pattern MEETING_ID = Pattern.compile("zoom\\.us/[jw]/(\\d{9,12})");
	private static final Pattern BLOCK = Pattern.compile("(?s)\\s*" + Pattern.quote(MARKER) + ".*$");

	private ZoomLinks() {
	}

	/** The first Zoom join link in any of the texts, or null. */
	public static String find(String... texts) {
		for (String t : texts) {
			if (t == null) {
				continue;
			}
			Matcher m = LINK.matcher(t);
			if (m.find()) {
				return m.group();
			}
		}
		return null;
	}

	/** The Zoom meeting id in a join link, or null. */
	public static String meetingId(String url) {
		if (url == null) {
			return null;
		}
		Matcher m = MEETING_ID.matcher(url);
		return m.find() ? m.group(1) : null;
	}

	/** The details without the block Utessa added (the block is always last). */
	public static String strip(String description) {
		if (description == null) {
			return null;
		}
		String out = BLOCK.matcher(description).replaceFirst("");
		return out.isBlank() ? null : out;
	}

	/** The details with the Zoom block at the end (an older block is replaced). */
	public static String withBlock(String description, String joinUrl, String meetingId, String passcode) {
		String base = strip(description);
		StringBuilder b = new StringBuilder();
		if (base != null) {
			b.append(base.stripTrailing()).append("\n\n");
		}
		b.append(MARKER).append('\n').append(joinUrl);
		if (meetingId != null && !meetingId.isBlank()) {
			b.append("\nMeeting ID: ").append(spaced(meetingId));
		}
		if (passcode != null && !passcode.isBlank()) {
			b.append("\nPasscode: ").append(passcode);
		}
		return b.toString();
	}

	/** 85746065432 → 857 4606 5432, the way Zoom shows it. */
	static String spaced(String id) {
		if (id.length() < 10) {
			return id;
		}
		int first = id.length() - 8;
		return id.substring(0, first) + " " + id.substring(first, first + 4) + " " + id.substring(first + 4);
	}
}
