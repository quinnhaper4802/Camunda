package com.example.orders.activity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/** One change made through the API: who, what, to which subject, and how it ended. No request bodies. */
@Entity
@Table(name = "activity_log", indexes = {@Index(columnList = "at"), @Index(columnList = "subject")})
public class ActivityEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false)
  private Instant at;

  @Column(length = 64)
  private String username;

  @Column(nullable = false, length = 8)
  private String method;

  /** The endpoint, e.g. {@code /orders/{orderId}/cancel}. */
  @Column(nullable = false, length = 200)
  private String pattern;

  @Column(nullable = false, length = 300)
  private String path;

  /** The order, product, code... it was about: the first path variable, or the id of what was created. */
  @Column(length = 120)
  private String subject;

  /** "Order · cancel": controller and method, in words. */
  @Column(nullable = false, length = 120)
  private String action;

  @Column(nullable = false)
  private int status;

  @Column(nullable = false)
  private int millis;

  /** dashboard or api. */
  @Column(nullable = false, length = 16)
  private String client;

  protected ActivityEntity() {}

  ActivityEntity(Instant at, String username, String method, String pattern, String path, String subject, String action,
      int status, int millis, String client) {
    this.at = at;
    this.username = cut(username, 64);
    this.method = method;
    this.pattern = cut(pattern, 200);
    this.path = cut(path, 300);
    this.subject = cut(subject, 120);
    this.action = cut(action, 120);
    this.status = status;
    this.millis = millis;
    this.client = client;
  }

  private static String cut(String s, int max) {
    return s == null || s.length() <= max ? s : s.substring(0, max);
  }

  public Long getId() { return id; }
  public Instant getAt() { return at; }
  public String getUsername() { return username; }
  public String getMethod() { return method; }
  public String getPattern() { return pattern; }
  public String getPath() { return path; }
  public String getSubject() { return subject; }
  public String getAction() { return action; }
  public int getStatus() { return status; }
  public int getMillis() { return millis; }
  public String getClient() { return client; }
}
