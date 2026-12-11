package com.example.orders.notes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orders.notes.OrderNotes.Note;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.OrderService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.web.server.ResponseStatusException;

@DataJpaTest
@Import({OrderService.class, OrderNotes.class})
class OrderNotesTest {

  @Autowired private OrderService orders;
  @Autowired private OrderNotes notes;

  @BeforeEach
  void orders() {
    orders.register("ORD-1", 1L, "api", "ana@example.com", "VIP", 10.0);
    orders.register("ORD-2", 2L, "api", "ana@example.com", "VIP", 10.0);
  }

  @Test
  void notesAreListedNewestFirstAndSayWhoWroteThem() throws Exception {
    notes.add("ORD-1", "  First  ", " Anna ", "api");
    Thread.sleep(5);
    notes.add("ORD-1", "Second", " ", "api");
    assertThat(notes.of("ORD-1")).extracting(n -> n.author() + ": " + n.text()).containsExactly("api: Second", "Anna: First");
    assertThat(notes.of("ORD-2")).isEmpty();
    assertThat(notes.counts(List.of("ORD-1", "ORD-2", "ORD-9"))).isEqualTo(Map.of("ORD-1", 2L));
    assertThat(notes.counts(List.of())).isEmpty();
  }

  @Test
  void aNoteIsDeletedOnlyThroughItsOwnOrder() {
    Note note = notes.add("ORD-1", "Wrong order", null, "api");
    assertThatThrownBy(() -> notes.delete("ORD-2", note.noteId())).isInstanceOf(ResponseStatusException.class);
    assertThat(notes.of("ORD-1")).hasSize(1);
    notes.delete("ORD-1", note.noteId());
    assertThat(notes.of("ORD-1")).isEmpty();
  }

  @Test
  void anUnknownOrderAndTooManyNotesAreRefused() {
    assertThatThrownBy(() -> notes.add("ORD-9", "x", null, "api")).isInstanceOf(OrderNotFoundException.class);
    assertThatThrownBy(() -> notes.of("ORD-9")).isInstanceOf(OrderNotFoundException.class);
    for (int i = 0; i < OrderNotes.MAX_PER_ORDER; i++) {
      notes.add("ORD-2", "note " + i, null, "api");
    }
    assertThatThrownBy(() -> notes.add("ORD-2", "one more", null, "api")).hasMessageContaining("409");
  }
}
