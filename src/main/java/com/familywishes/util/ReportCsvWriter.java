package com.familywishes.util;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Builds the CSV files offered by the admin report exports. */
public final class ReportCsvWriter {
  private static final String MASKED_SECRET = "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022";
  private static final String EMPTY = "\u2014";

  private ReportCsvWriter() {}

  public static byte[] toCsv(List<String> header, List<List<?>> rows) {
    StringBuilder csv = new StringBuilder("\uFEFF");
    appendRow(csv, header);
    for (List<?> row : rows) {
      csv.append('\n');
      appendRow(csv, row);
    }
    return csv.toString().getBytes(StandardCharsets.UTF_8);
  }

  /** Mirrors the UI's SensitiveDataService.maskEmail so exports match what is on screen. */
  public static String maskEmail(String email) {
    if (email == null || email.isBlank()) {
      return EMPTY;
    }
    int at = email.indexOf('@');
    String local = at >= 0 ? email.substring(0, at) : email;
    String domain = at >= 0 ? email.substring(at) : "";
    String first = local.substring(0, Math.min(4, local.length()));
    String tail = local.length() > 10 ? local.substring(local.length() - 6) : "";
    return first + "****" + tail + domain;
  }

  public static String maskSecret(String value) {
    return value == null || value.isBlank() ? EMPTY : MASKED_SECRET;
  }

  private static void appendRow(StringBuilder csv, List<?> values) {
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) {
        csv.append(',');
      }
      csv.append(cell(values.get(i)));
    }
  }

  private static String cell(Object value) {
    String text = value == null ? "" : String.valueOf(value);
    if (text.indexOf(',') < 0
        && text.indexOf('"') < 0
        && text.indexOf('\n') < 0
        && text.indexOf('\r') < 0) {
      return text;
    }
    return '"' + text.replace("\"", "\"\"") + '"';
  }
}
