package com.example.orders.returns;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * A photo the customer attached to a return. The picture itself lives in Camunda's document
 * store; this row keeps the document reference (store, id, content hash) and what the API shows.
 */
@Entity
@Table(name = "return_photos", indexes = @Index(name = "idx_return_photos_return", columnList = "returnId"))
public class ReturnPhotoEntity {

  @Id
  @Column(length = 32)
  private String photoId;

  @Column(nullable = false, length = 64)
  private String returnId;

  @Column(nullable = false, length = 100)
  private String documentId;

  @Column(length = 100)
  private String storeId;

  @Column(length = 100)
  private String contentHash;

  @Column(nullable = false, length = 120)
  private String fileName;

  @Column(nullable = false, length = 40)
  private String contentType;

  private long size;

  @Column(nullable = false)
  private Instant uploadedAt;

  protected ReturnPhotoEntity() {}

  public ReturnPhotoEntity(String photoId, String returnId, String documentId, String storeId, String contentHash,
      String fileName, String contentType, long size) {
    this.photoId = photoId;
    this.returnId = returnId;
    this.documentId = documentId;
    this.storeId = storeId;
    this.contentHash = contentHash;
    this.fileName = fileName;
    this.contentType = contentType;
    this.size = size;
    this.uploadedAt = Instant.now();
  }

  public String getPhotoId() { return photoId; }
  public String getReturnId() { return returnId; }
  public String getDocumentId() { return documentId; }
  public String getStoreId() { return storeId; }
  public String getContentHash() { return contentHash; }
  public String getFileName() { return fileName; }
  public String getContentType() { return contentType; }
  public long getSize() { return size; }
  public Instant getUploadedAt() { return uploadedAt; }
}
