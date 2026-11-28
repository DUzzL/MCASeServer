package de.mcaseserver.web.auth.qr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class QrSvgTest {
	private static final String OTPAUTH =
		"otpauth://totp/MCASeServer:Steve?secret=JBSWY3DPEHPK3PXP&issuer=MCASeServer&algorithm=SHA1&digits=6&period=30";

	@Test
	void smallInputIsVersionOne() {
		QrCode qr = QrCode.encodeText("HELLO", QrCode.Ecc.MEDIUM);
		assertEquals(1, qr.version);
		assertEquals(21, qr.size);
		String svg = QrSvg.toSvg("HELLO", 4);
		assertTrue(svg.contains("viewBox=\"0 0 29 29\""), svg);
	}

	@Test
	void otpauthUriFitsSmallVersion() {
		QrCode qr = QrCode.encodeText(OTPAUTH, QrCode.Ecc.MEDIUM);
		assertTrue(qr.version >= 1 && qr.version <= 8, "version " + qr.version);
		assertEquals(qr.version * 4 + 17, qr.size);
		Matcher m = Pattern.compile("viewBox=\"0 0 ([0-9]+) ([0-9]+)\"").matcher(QrSvg.toSvg(OTPAUTH, 4));
		assertTrue(m.find());
		assertEquals(qr.size + 8, Integer.parseInt(m.group(1)));
		assertEquals(m.group(1), m.group(2));
	}

	@Test
	void svgIsInert() {
		String svg = QrSvg.toSvg(OTPAUTH, 2);
		assertTrue(svg.startsWith("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox="));
		assertTrue(svg.endsWith("</svg>"));
		String lower = svg.toLowerCase(Locale.ROOT);
		assertFalse(lower.contains("<script"));
		assertFalse(lower.contains("href"));
		assertFalse(lower.contains("style"));
		assertFalse(lower.contains("<image"));
		assertFalse(lower.contains("url("));
		assertFalse(lower.contains("onload"));
		assertTrue(lower.contains("fill=\"#000000\""));
		assertTrue(lower.contains("fill=\"#ffffff\""));
	}

	@Test
	void pathMatchesModules() {
		QrCode qr = QrCode.encodeText("HELLO", QrCode.Ecc.MEDIUM);
		String svg = QrSvg.toSvg("HELLO", 0);
		Matcher m = Pattern.compile(" d=\"([^\"]*)\"").matcher(svg);
		assertTrue(m.find());
		String path = m.group(1);
		boolean[][] drawn = new boolean[qr.size][qr.size];
		Matcher r = Pattern.compile("M([0-9]+) ([0-9]+)h([0-9]+)v1h-([0-9]+)z").matcher(path);
		int end = 0;
		while (r.find()) {
			assertEquals(end, r.start());
			end = r.end();
			int x = Integer.parseInt(r.group(1));
			int y = Integer.parseInt(r.group(2));
			int w = Integer.parseInt(r.group(3));
			assertEquals(w, Integer.parseInt(r.group(4)));
			for (int i = 0; i < w; i++) {
				drawn[y][x + i] = true;
			}
		}
		assertEquals(path.length(), end);
		for (int y = 0; y < qr.size; y++) {
			for (int x = 0; x < qr.size; x++) {
				assertEquals(qr.getModule(x, y), drawn[y][x], x + "," + y);
			}
		}
	}

	@Test
	void borderZeroAndMaxAccepted() {
		assertTrue(QrSvg.toSvg("A", 0).contains("viewBox=\"0 0 21 21\""));
		assertTrue(QrSvg.toSvg("A", QrSvg.MAX_BORDER).contains("viewBox=\"0 0 85 85\""));
	}

	@Test
	void invalidBorderRejected() {
		assertThrows(IllegalArgumentException.class, () -> QrSvg.toSvg("A", -1));
		assertThrows(IllegalArgumentException.class, () -> QrSvg.toSvg("A", QrSvg.MAX_BORDER + 1));
	}

	@Test
	void nullRejected() {
		assertThrows(IllegalArgumentException.class, () -> QrSvg.toSvg(null, 4));
	}

	@Test
	void textBeyondCapacityThrows() {
		// Version 40-M holds 2331 bytes.
		assertThrows(IllegalArgumentException.class, () -> QrSvg.toSvg("a".repeat(2400), 4));
		assertThrows(DataTooLongException.class, () -> QrCode.encodeText("a".repeat(2400), QrCode.Ecc.MEDIUM));
	}

	@Test
	void largestPayloadStillWorks() {
		assertTrue(QrSvg.toSvg("a".repeat(2331), 4).contains("viewBox=\"0 0 185 185\""));
	}
}
