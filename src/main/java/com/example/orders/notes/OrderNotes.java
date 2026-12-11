package com.example.orders.notes;

import com.example.orders.order.OrderService;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Team notes on orders: who called, what was promised, why somebody waits. They are kept in the app and not
 * in process variables, so they outlive the instance, can be added after it ended, and never reach a job
 * worker or a customer message.
 */
@Service
public class OrderNotes {

  /** More than this is a conversation, not a note. */
  static final int MAX_PER_ORDER = 100;

  public record Note(String noteId, String orderId, String text, String author, Instant createdAt) {
    static Note of(OrderNoteEntity n) {
      return new Note(n.getNoteId(), n.getOrderId(), n.getText(), n.getAuthor(), n.getCreatedAt());
    }
  }

  private final OrderNoteRepository notes;
  private final OrderService orders;

  public OrderNotes(OrderNoteRepository notes, OrderService orders) {
    this.notes = notes;
    this.orders = orders;
  }

  /** Newest first. */
  @Transactional(readOnly = true)
  public List<Note> of(String orderId) {
    orders.get(orderId); // unknown order: 404
    return notes.findByOrderIdOrderByCreatedAtDesc(orderId).stream().map(Note::of).toList();
  }

  @Transactional
  public Note add(String orderId, String text, String author, String login) {
    orders.get(orderId);
    if (notes.countByOrderId(orderId) >= MAX_PER_ORDER) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Order " + orderId + " has " + MAX_PER_ORDER + " notes already.");
    }
    return Note.of(notes.save(new OrderNoteEntity("NOTE-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
        orderId, text.strip(), author == null || author.isBlank() ? login : author.strip(), login)));
  }

  @Transactional
  public void delete(String orderId, String noteId) {
    OrderNoteEntity note = notes.findById(noteId).filter(n -> n.getOrderId().equals(orderId))
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order " + orderId + " has no note " + noteId + "."));
    notes.delete(note);
  }

  /** How many notes each of these orders has. */
  @Transactional(readOnly = true)
  public Map<String, Long> counts(Collection<String> orderIds) {
    return orderIds.isEmpty() ? Map.of() : notes.countByOrders(orderIds).stream()
        .collect(Collectors.toMap(r -> (String) r[0], r -> (Long) r[1]));
  }
}
