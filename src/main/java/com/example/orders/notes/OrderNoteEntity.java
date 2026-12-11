package com.example.orders.notes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/** Something the team wrote down about an order. Customers never see it, and no process reads it. */
@Entity
@Table(name = "order_notes", indexes = @Index(name = "idx_order_notes_order", columnList = "orderId"))
public class OrderNoteEntity {

  @Id
  @Column(length = 64)
  private String noteId;

  @Column(nullable = false, length = 64)
  private String orderId;

  @Column(nullable = false, length = 1000)
  private String text;

  /** The name somebody typed; {@code login} is who was signed in. */
  @Column(nullable = false, length = 60)
  private String author;

  @Column(nullable = false, length = 64)
  private String login;

  @Column(nullable = false)
  private Instant createdAt;

  protected OrderNoteEntity() {}

  OrderNoteEntity(String noteId, String orderId, String text, String author, String login) {
    this.noteId = noteId;
    this.orderId = orderId;
    this.text = text;
    this.author = author;
    this.login = login;
    this.createdAt = Instant.now();
  }

  public String getNoteId() { return noteId; }
  public String getOrderId() { return orderId; }
  public String getText() { return text; }
  public String getAuthor() { return author; }
  public String getLogin() { return login; }
  public Instant getCreatedAt() { return createdAt; }
}
