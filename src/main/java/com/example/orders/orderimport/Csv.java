package com.example.orders.orderimport;

import java.util.ArrayList;
import java.util.List;

/** Reads CSV as spreadsheets write it: quoted fields, commas or semicolons, any line ending. */
final class Csv {

  /** {@code line} is where the row starts in the file, from 1. */
  record Row(int line, List<String> fields) {
    boolean isBlank() {
      return fields.stream().allMatch(String::isBlank);
    }
  }

  private Csv() {}

  /** The separator is whatever the first line has more of outside quotes: Excel uses ";" in many countries. */
  static char separator(String text) {
    int commas = 0;
    int semicolons = 0;
    boolean quoted = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '"') {
        quoted = !quoted;
      } else if (!quoted && (c == '\n' || c == '\r')) {
        break;
      } else if (!quoted && c == ',') {
        commas++;
      } else if (!quoted && c == ';') {
        semicolons++;
      }
    }
    return semicolons > commas ? ';' : ',';
  }

  static List<Row> read(String text, char separator) {
    List<Row> rows = new ArrayList<>();
    List<String> fields = new ArrayList<>();
    StringBuilder field = new StringBuilder();
    boolean quoted = false;
    int line = 1;
    int start = 1;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\n' || c == '\r' && !(i + 1 < text.length() && text.charAt(i + 1) == '\n')) {
        line++;
      }
      if (quoted) {
        if (c != '"') {
          field.append(c);
        } else if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
          field.append('"');
          i++;
        } else {
          quoted = false;
        }
      } else if (c == '"' && field.isEmpty()) {
        quoted = true;
      } else if (c == separator) {
        fields.add(field.toString());
        field.setLength(0);
      } else if (c == '\n') {
        fields.add(field.toString());
        field.setLength(0);
        rows.add(new Row(start, List.copyOf(fields)));
        fields.clear();
        start = line;
      } else if (c == '\r') {
        if (i + 1 >= text.length() || text.charAt(i + 1) != '\n') { // an old Mac line ending
          fields.add(field.toString());
          field.setLength(0);
          rows.add(new Row(start, List.copyOf(fields)));
          fields.clear();
          start = line;
        }
      } else {
        field.append(c);
      }
    }
    if (quoted) {
      throw new IllegalArgumentException("A quote opened in the row at line " + start + " is never closed.");
    }
    if (!fields.isEmpty() || !field.isEmpty()) {
      fields.add(field.toString());
      rows.add(new Row(start, List.copyOf(fields)));
    }
    return rows;
  }
}
