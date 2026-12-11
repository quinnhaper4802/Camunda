package com.example.orders.api;

import com.example.orders.notes.OrderNotes;
import com.example.orders.notes.OrderNotes.Note;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Team notes on an order. */
@Validated
@RestController
public class NoteController {

  public record NoteRequest(@NotBlank @Size(max = 1000) String text, @Size(max = 60) String author) {}

  public record CountRequest(@NotEmpty @Size(max = 200) List<@NotBlank String> orderIds) {}

  private final OrderNotes notes;

  public NoteController(OrderNotes notes) {
    this.notes = notes;
  }

  @GetMapping("/orders/{orderId}/notes")
  public List<Note> list(@PathVariable String orderId) {
    return notes.of(orderId);
  }

  @PostMapping("/orders/{orderId}/notes")
  @ResponseStatus(HttpStatus.CREATED)
  public Note add(@PathVariable String orderId, @Valid @RequestBody NoteRequest request, Principal user) {
    return notes.add(orderId, request.text(), request.author(), user.getName());
  }

  @DeleteMapping("/orders/{orderId}/notes/{noteId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable String orderId, @PathVariable String noteId) {
    notes.delete(orderId, noteId);
  }

  /** For a list of orders: how many notes each has (only those that have any). A POST because of the ids. */
  @PostMapping("/orders/notes/count")
  public Map<String, Long> counts(@Valid @RequestBody CountRequest request) {
    return notes.counts(request.orderIds());
  }
}
