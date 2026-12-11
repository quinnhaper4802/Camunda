package com.example.orders.tags;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/** One tag on one order. The id is made of both, so the database allows each tag once per order. */
@Entity
@Table(name = "order_tags", indexes = {@Index(name = "idx_order_tags_order", columnList = "orderId"),
    @Index(name = "idx_order_tags_tag", columnList = "tag")})
public class OrderTagEntity {

  @Id
  @Column(length = 100)
  private String id;

  @Column(nullable = false, length = 64)
  private String orderId;

  @Column(nullable = false, length = 30)
  private String tag;

  @Column(nullable = false, length = 64)
  private String login;

  @Column(nullable = false)
  private Instant createdAt;

  protected OrderTagEntity() {}

  OrderTagEntity(String orderId, String tag, String login) {
    this.id = id(orderId, tag);
    this.orderId = orderId;
    this.tag = tag;
    this.login = login;
    this.createdAt = Instant.now();
  }

  static String id(String orderId, String tag) {
    return orderId + "#" + tag;
  }

  public String getOrderId() { return orderId; }
  public String getTag() { return tag; }
}
