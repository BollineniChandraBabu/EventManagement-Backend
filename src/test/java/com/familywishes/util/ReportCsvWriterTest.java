package com.familywishes.util;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReportCsvWriterTest {

  @Test
  void masksEmailLikeTheUi() {
    assertEquals("alic****@example.com", ReportCsvWriter.maskEmail("alice@example.com"));
    assertEquals(
        "very****123456@example.com", ReportCsvWriter.maskEmail("verylongname123456@example.com"));
    assertEquals("\u2014", ReportCsvWriter.maskEmail(null));
  }

  @Test
  void masksPasswords() {
    assertEquals(
        "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022", ReportCsvWriter.maskSecret("secret"));
    assertEquals("\u2014", ReportCsvWriter.maskSecret(" "));
  }

  @Test
  void quotesCellsThatContainSeparatorsOrQuotes() {
    byte[] csv =
        ReportCsvWriter.toCsv(List.of("Name", "Note"), List.of(List.of("A, B", "He said \"hi\"")));

    String text = new String(csv, StandardCharsets.UTF_8);
    assertTrue(text.startsWith("\uFEFFName,Note"));
    assertTrue(text.contains("\"A, B\""));
    assertTrue(text.contains("\"He said \"\"hi\"\"\""));
  }

  @Test
  void writesAHeaderWhenThereAreNoRows() {
    String text =
        new String(
            ReportCsvWriter.toCsv(List.of("Email", "IP"), List.of()), StandardCharsets.UTF_8);

    assertEquals("\uFEFFEmail,IP", text);
  }
}
