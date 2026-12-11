package com.example.orders.orderimport;

import com.example.orders.inventory.InventoryService;
import com.example.orders.inventory.InventoryService.ProductView;
import com.example.orders.model.OrderItem;
import com.example.orders.model.OrderRequest;
import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import com.example.orders.process.OrderPlacement;
import com.example.orders.promotions.InvalidPromoCodeException;
import com.example.orders.recall.RecalledProductException;
import jakarta.validation.Validator;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Orders from a CSV file, one process instance per row.
 *
 * <ul>
 *   <li>All or nothing: if a row is wrong, no order is placed.</li>
 *   <li>Sending the same file again places nothing twice. The order id is a hash of the file and the row, so
 *       a second run finds the orders of the first one, also when Camunda stopped answering halfway.</li>
 * </ul>
 */
@Service
public class OrderImport {

  public static final int MAX_ROWS = 200;
  public static final String SOURCE = "import";
  private static final Logger LOG = LoggerFactory.getLogger(OrderImport.class);

  public enum State { READY, ALREADY_IMPORTED, INVALID, PLACED, FAILED }

  /** {@code line}: the line in the file. {@code orderId}: null if the row is wrong. */
  public record RowResult(int line, State state, String orderId, String customerEmail, Double amount, List<OrderItem> items,
      List<String> problems, List<String> warnings) {}

  public record Report(int rows, long ready, long alreadyImported, long invalid, long placed, long failed,
      List<RowResult> results) {
    static Report of(List<RowResult> results) {
      Map<State, Long> n = results.stream().collect(Collectors.groupingBy(RowResult::state, Collectors.counting()));
      return new Report(results.size(), n.getOrDefault(State.READY, 0L), n.getOrDefault(State.ALREADY_IMPORTED, 0L),
          n.getOrDefault(State.INVALID, 0L), n.getOrDefault(State.PLACED, 0L), n.getOrDefault(State.FAILED, 0L), results);
    }
  }

  private record Checked(RowResult result, OrderRequest request) {}

  /** Column name without spaces, dashes and case -> field. "batch" is only there to make a file different. */
  private static final Map<String, String> COLUMNS = Map.ofEntries(
      Map.entry("customeremail", "customerEmail"), Map.entry("email", "customerEmail"),
      Map.entry("amount", "amount"), Map.entry("items", "items"),
      Map.entry("customertier", "customerTier"), Map.entry("tier", "customerTier"),
      Map.entry("paymentmethod", "paymentMethod"), Map.entry("promocode", "promoCode"),
      Map.entry("shippingaddress", "shippingAddress"), Map.entry("address", "shippingAddress"),
      Map.entry("shippingcountry", "shippingCountry"), Map.entry("country", "shippingCountry"),
      Map.entry("expressshipping", "expressShipping"), Map.entry("express", "expressShipping"),
      Map.entry("batch", "batch"));
  private static final Set<String> YES = Set.of("true", "yes", "y", "1", "x");
  private static final Set<String> NO = Set.of("", "false", "no", "n", "0");

  private final OrderPlacement placement;
  private final OrderService orders;
  private final InventoryService inventory;
  private final Validator validator;

  public OrderImport(OrderPlacement placement, OrderService orders, InventoryService inventory, Validator validator) {
    this.placement = placement;
    this.orders = orders;
    this.inventory = inventory;
    this.validator = validator;
  }

  /** What {@link #place} would do. Places nothing. */
  public Report check(byte[] file) {
    return Report.of(read(file).stream().map(Checked::result).toList());
  }

  /** Places every order that isn't there yet, or none if a row is wrong. */
  public synchronized Report place(byte[] file) { // one at a time, so a double click can't start an order twice
    List<Checked> rows = read(file);
    if (rows.stream().anyMatch(r -> r.result().state() == State.INVALID)) {
      return Report.of(rows.stream().map(Checked::result).toList());
    }
    List<RowResult> results = new ArrayList<>();
    String stopped = null;
    for (Checked row : rows) {
      RowResult r = row.result();
      if (r.state() != State.READY) {
        results.add(r);
      } else if (stopped != null) {
        results.add(with(r, State.FAILED, "Not tried: an order before it could not be placed."));
      } else {
        try {
          placement.place(r.orderId(), SOURCE, row.request());
          results.add(with(r, State.PLACED, null));
        } catch (RuntimeException e) {
          LOG.warn("[import] order {} (line {}) could not be placed: {}", r.orderId(), r.line(), e.toString());
          stopped = "Camunda did not start the order. Send the same file again later: orders already placed are not placed twice.";
          results.add(with(r, State.FAILED, stopped));
        }
      }
    }
    Report report = Report.of(results);
    LOG.info("[import] {} rows: {} placed, {} already there, {} failed", report.rows(), report.placed(),
        report.alreadyImported(), report.failed());
    return report;
  }

  private static RowResult with(RowResult r, State state, String problem) {
    return new RowResult(r.line(), state, r.orderId(), r.customerEmail(), r.amount(), r.items(),
        problem == null ? List.of() : List.of(problem), r.warnings());
  }

  private List<Checked> read(byte[] file) {
    String text = decode(file);
    char separator = Csv.separator(text);
    List<Csv.Row> rows;
    try {
      rows = Csv.read(text, separator).stream().filter(r -> !r.isBlank()).toList();
    } catch (IllegalArgumentException e) {
      throw bad(e.getMessage());
    }
    if (rows.size() < 2) {
      throw bad("The file needs a line with the column names and at least one order.");
    }
    if (rows.size() - 1 > MAX_ROWS) {
      throw bad("The file has " + (rows.size() - 1) + " orders; at most " + MAX_ROWS + " fit in one import.");
    }
    List<String> columns = columns(rows.get(0));
    String fileHash = hash(text.replace("\r\n", "\n").replace('\r', '\n').strip());
    Map<String, ProductView> products = inventory.products().stream()
        .collect(Collectors.toMap(ProductView::sku, p -> p, (a, b) -> a));
    List<Checked> result = new ArrayList<>();
    for (int i = 1; i < rows.size(); i++) {
      result.add(check(rows.get(i), columns, separator, "ORD-" + hash(fileHash + "/" + i).substring(0, 10), products));
    }
    return result;
  }

  private static List<String> columns(Csv.Row header) {
    List<String> columns = new ArrayList<>();
    for (String name : header.fields()) {
      String field = COLUMNS.get(name.toLowerCase(Locale.ROOT).replaceAll("[\\s_-]", ""));
      if (field == null && !name.isBlank()) {
        throw bad("Unknown column \"" + shorten(name) + "\". Columns: customerEmail, amount, items, customerTier, paymentMethod, "
            + "promoCode, shippingAddress, shippingCountry, expressShipping, batch.");
      }
      if (field != null && columns.contains(field)) {
        throw bad("Column " + field + " is there twice.");
      }
      columns.add(field);
    }
    for (String needed : List.of("customerEmail", "amount", "items")) {
      if (!columns.contains(needed)) {
        throw bad("Column " + needed + " is missing.");
      }
    }
    return columns;
  }

  private Checked check(Csv.Row row, List<String> columns, char separator, String orderId,
      Map<String, ProductView> products) {
    List<String> problems = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    Map<String, String> values = new HashMap<>();
    for (int i = 0; i < row.fields().size(); i++) {
      String value = row.fields().get(i).strip();
      if (i < columns.size() && columns.get(i) != null) {
        values.put(columns.get(i), value);
      } else if (!value.isEmpty()) {
        problems.add("More fields than columns: put quotes around a text with a \"" + separator + "\" in it.");
        break;
      }
    }
    Double amount = amount(values.getOrDefault("amount", ""), separator, problems);
    List<OrderItem> items = items(values.getOrDefault("items", ""), problems);
    String express = values.getOrDefault("expressShipping", "").toLowerCase(Locale.ROOT);
    if (!YES.contains(express) && !NO.contains(express)) {
      problems.add("expressShipping: yes or no, not \"" + shorten(express) + "\"");
    }
    OrderRequest request = new OrderRequest(values.getOrDefault("customerEmail", ""),
        upper(values.get("customerTier")), amount == null ? 1 : amount, items, upper(values.get("paymentMethod")), false,
        blankToNull(values.get("promoCode")), null, blankToNull(values.get("shippingAddress")),
        upper(values.get("shippingCountry")), YES.contains(express));
    validator.validate(request).stream().map(v -> v.getPropertyPath() + ": " + v.getMessage()).sorted().forEach(problems::add);
    if (problems.isEmpty()) {
      try {
        placement.check(request);
      } catch (RecalledProductException e) {
        problems.add(e.getMessage());
      } catch (InvalidPromoCodeException e) {
        problems.add("promoCode: " + e.getMessage());
      }
      warnings.addAll(stockWarnings(items, products));
    }
    State state = !problems.isEmpty() ? State.INVALID : alreadyThere(orderId) ? State.ALREADY_IMPORTED : State.READY;
    return new Checked(new RowResult(row.line(), state, state == State.INVALID ? null : orderId, request.customerEmail(),
        amount, items, problems, state == State.READY ? warnings : List.of()), request);
  }

  /** An order without an instance is one that Camunda never started: it can be tried again. */
  private boolean alreadyThere(String orderId) {
    try {
      OrderEntity order = orders.get(orderId);
      return order.getProcessInstanceKey() != null;
    } catch (OrderNotFoundException e) {
      return false;
    }
  }

  private static List<String> stockWarnings(List<OrderItem> items, Map<String, ProductView> products) {
    List<String> warnings = new ArrayList<>();
    for (OrderItem item : items) {
      ProductView product = products.get(item.sku());
      if (product == null) {
        warnings.add(item.sku() + " is not a product here: the order would be cancelled.");
      } else if (product.stock() < item.quantity()) {
        warnings.add(item.sku() + ": only " + product.stock() + " in stock now.");
      }
    }
    return warnings;
  }

  /** "1234.50"; also "1234,50" in a file with semicolons, where the comma can only be a decimal comma. */
  private static Double amount(String text, char separator, List<String> problems) {
    String t = separator == ';' && text.matches("\\d+,\\d{1,2}") ? text.replace(',', '.') : text;
    if (!t.matches("\\d{1,9}(\\.\\d{1,2})?")) {
      problems.add(text.isEmpty() ? "amount: missing" : "amount: \"" + shorten(text) + "\" is not an amount like 1234.50");
      return null;
    }
    return Double.valueOf(t);
  }

  /** "SKU-1:2 | SKU-2": items separated by |, each with a quantity after a colon (1 if there is none). */
  private static List<OrderItem> items(String text, List<String> problems) {
    List<OrderItem> items = new ArrayList<>();
    for (String part : text.split("[|,;]")) {
      String item = part.strip();
      if (item.isEmpty()) {
        continue;
      }
      int colon = item.lastIndexOf(':');
      String quantity = colon < 0 ? "1" : item.substring(colon + 1).strip();
      if (!quantity.matches("\\d{1,6}")) {
        problems.add("items: \"" + shorten(item) + "\" is not like SKU-1:2");
        continue;
      }
      items.add(new OrderItem(colon < 0 ? item : item.substring(0, colon).strip(), Integer.parseInt(quantity)));
    }
    return items;
  }

  private static String upper(String text) {
    return text == null || text.isBlank() ? null : text.toUpperCase(Locale.ROOT);
  }

  private static String blankToNull(String text) {
    return text == null || text.isBlank() ? null : text;
  }

  private static String shorten(String text) {
    return text.length() <= 40 ? text : text.substring(0, 40) + "…";
  }

  /** UTF-8, or else the Windows encoding that older Excel versions write. */
  private static String decode(byte[] file) {
    String text;
    try {
      text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file)).toString();
    } catch (CharacterCodingException e) {
      text = new String(file, Charset.forName("windows-1252"));
    }
    if (text.indexOf('\0') >= 0) {
      throw bad("This is not a CSV file. In a spreadsheet, save it as CSV first.");
    }
    return text.startsWith("\uFEFF") ? text.substring(1) : text;
  }

  private static String hash(String text) {
    try {
      return HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static ResponseStatusException bad(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
