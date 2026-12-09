package com.example.orders.returns;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.response.DocumentReferenceResponse;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Photos on returns, kept in Camunda's document store.
 *
 * <ul>
 *   <li>Upload: {@code newCreateDocumentCommand}, tied to the return's process instance.</li>
 *   <li>The instance gets the variable {@code damagePhotos}: the list of document references,
 *       which the "Inspect returned item" form shows with a document preview.</li>
 *   <li>Download: {@code newDocumentContentGetRequest}, streamed through the app so the browser
 *       never needs Camunda credentials.</li>
 * </ul>
 */
@Service
public class ReturnPhotoService {

  private static final Logger LOG = LoggerFactory.getLogger(ReturnPhotoService.class);

  public static final String VARIABLE = "damagePhotos";
  public static final int MAX_PHOTOS = 5;
  public static final long MAX_BYTES = 5L * 1024 * 1024;
  /** Camunda deletes the documents afterwards; long enough for any return. */
  static final Duration KEEP_FOR = Duration.ofDays(90);

  private final CamundaClient camunda;
  private final ReturnPhotoRepository photos;
  private final ReturnService returns;

  public ReturnPhotoService(CamundaClient camunda, ReturnPhotoRepository photos, ReturnService returns) {
    this.camunda = camunda;
    this.photos = photos;
    this.returns = returns;
  }

  public record PhotoView(String photoId, String fileName, String contentType, long size, String documentId,
      String url, java.time.Instant uploadedAt) {

    static PhotoView of(ReturnPhotoEntity p) {
      return new PhotoView(p.getPhotoId(), p.getFileName(), p.getContentType(), p.getSize(), p.getDocumentId(),
          "/returns/" + p.getReturnId() + "/photos/" + p.getPhotoId(), p.getUploadedAt());
    }
  }

  public record Content(String contentType, String fileName, byte[] bytes) {}

  public List<PhotoView> list(String returnId) {
    returns.get(returnId); // 404 if unknown
    return photos.findByReturnIdOrderByUploadedAtAsc(returnId).stream().map(PhotoView::of).toList();
  }

  /** Stores a photo while the return is still open (until the inspection decided it). */
  public PhotoView add(String returnId, String originalName, byte[] bytes) {
    ReturnEntity ret = requireOpen(returnId, "add photos to");
    if (bytes == null || bytes.length == 0) {
      throw new PhotoProblemException(HttpStatus.BAD_REQUEST, "The file is empty.");
    }
    if (bytes.length > MAX_BYTES) {
      throw new PhotoProblemException(HttpStatus.PAYLOAD_TOO_LARGE, "A photo can be at most 5 MB.");
    }
    if (photos.countByReturnId(returnId) >= MAX_PHOTOS) {
      throw new ReturnConflictException("A return can have at most " + MAX_PHOTOS + " photos.");
    }
    // Trust the bytes, not the name or the browser's content type
    String contentType = imageType(bytes);
    if (contentType == null) {
      throw new PhotoProblemException(HttpStatus.BAD_REQUEST, "Only JPEG, PNG, GIF and WebP pictures can be attached.");
    }
    String fileName = cleanFileName(originalName, contentType);

    DocumentReferenceResponse doc = camunda.newCreateDocumentCommand()
        .content(bytes)
        .fileName(fileName)
        .contentType(contentType)
        .timeToLive(KEEP_FOR)
        .processDefinitionId(com.example.orders.process.ReturnProcessService.PROCESS_ID)
        .processInstanceKey(ret.getProcessInstanceKey())
        .customMetadata("returnId", returnId)
        .send().join();

    String photoId = "PH-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    ReturnPhotoEntity photo = photos.save(new ReturnPhotoEntity(photoId, returnId, doc.getDocumentId(),
        doc.getStoreId(), doc.getContentHash(), fileName, contentType, bytes.length));
    syncVariable(ret);
    return PhotoView.of(photo);
  }

  /** The picture, from Camunda's document store. */
  public Content content(String returnId, String photoId) {
    ReturnPhotoEntity photo = find(returnId, photoId);
    var request = camunda.newDocumentContentGetRequest(photo.getDocumentId());
    if (photo.getStoreId() != null) {
      request = request.storeId(photo.getStoreId());
    }
    if (photo.getContentHash() != null) {
      request = request.contentHash(photo.getContentHash());
    }
    try (InputStream in = request.send().join()) {
      return new Content(photo.getContentType(), photo.getFileName(), in.readAllBytes());
    } catch (ClientException e) {
      if (notFound(e)) {
        throw new PhotoProblemException(HttpStatus.GONE,
            "The photo is no longer in Camunda's document store (c8run keeps documents in memory until it restarts).");
      }
      throw e;
    } catch (IOException e) {
      throw new IllegalStateException("Reading photo " + photoId + " failed", e);
    }
  }

  /** Removes a photo while the return is still open. */
  public void delete(String returnId, String photoId) {
    ReturnEntity ret = requireOpen(returnId, "remove photos from");
    ReturnPhotoEntity photo = find(returnId, photoId);
    try {
      var command = camunda.newDeleteDocumentCommand(photo.getDocumentId());
      if (photo.getStoreId() != null) {
        command = command.storeId(photo.getStoreId());
      }
      command.send().join();
    } catch (ClientException e) {
      if (!notFound(e)) {
        throw e;
      }
      // Already gone from the store: just forget it
    }
    photos.delete(photo);
    syncVariable(ret);
  }

  /** The list of document references, in the form Camunda's forms and connectors understand. */
  List<Map<String, Object>> references(String returnId) {
    return photos.findByReturnIdOrderByUploadedAtAsc(returnId).stream().map(p -> {
      Map<String, Object> metadata = new LinkedHashMap<>();
      metadata.put("contentType", p.getContentType());
      metadata.put("fileName", p.getFileName());
      metadata.put("size", p.getSize());
      metadata.put("customProperties", Map.of("returnId", returnId, "photoId", p.getPhotoId()));
      Map<String, Object> ref = new LinkedHashMap<>();
      ref.put("camunda.document.type", "camunda");
      ref.put("storeId", p.getStoreId());
      ref.put("documentId", p.getDocumentId());
      ref.put("contentHash", p.getContentHash());
      ref.put("metadata", metadata);
      return ref;
    }).toList();
  }

  private void syncVariable(ReturnEntity ret) {
    try {
      camunda.newSetVariablesCommand(ret.getProcessInstanceKey())
          .variables(Map.of(VARIABLE, references(ret.getReturnId())))
          .send().join();
    } catch (ClientException e) {
      // The photo is stored and listed by the app; only the inspection form won't show it
      LOG.warn("Could not update {} on return {}: {}", VARIABLE, ret.getReturnId(), e.getMessage());
    }
  }

  private ReturnEntity requireOpen(String returnId, String action) {
    ReturnEntity ret = returns.get(returnId);
    if (ret.getStatus().isFinal()) {
      throw new ReturnConflictException("Cannot " + action + " a return that is " + ret.getStatus() + ".");
    }
    if (ret.getProcessInstanceKey() == null) {
      throw new ReturnConflictException("The return has no process instance yet.");
    }
    return ret;
  }

  private ReturnPhotoEntity find(String returnId, String photoId) {
    returns.get(returnId); // 404 for an unknown return
    return photos.findByPhotoIdAndReturnId(photoId, returnId).orElseThrow(() ->
        new PhotoProblemException(HttpStatus.NOT_FOUND, "Photo " + photoId + " not found on return " + returnId));
  }

  private static boolean notFound(ClientException e) {
    return e instanceof ClientHttpException http && http.code() == 404;
  }

  /** JPEG, PNG, GIF or WebP by their first bytes; null for anything else. */
  static String imageType(byte[] b) {
    if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
      return "image/jpeg";
    }
    if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
        && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
      return "image/png";
    }
    if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
        && (b[4] == '7' || b[4] == '9') && b[5] == 'a') {
      return "image/gif";
    }
    if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
        && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
      return "image/webp";
    }
    return null;
  }

  /** Keeps letters, digits, dot, dash and underscore; gives it the extension of what it really is. */
  static String cleanFileName(String name, String contentType) {
    String base = name == null ? "" : name.replace('\\', '/');
    base = base.substring(base.lastIndexOf('/') + 1);
    int dot = base.lastIndexOf('.');
    if (dot > 0) {
      base = base.substring(0, dot);
    }
    base = base.replaceAll("[^A-Za-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
    if (base.isEmpty()) {
      base = "photo";
    }
    if (base.length() > 100) {
      base = base.substring(0, 100);
    }
    String ext = switch (contentType) {
      case "image/png" -> ".png";
      case "image/gif" -> ".gif";
      case "image/webp" -> ".webp";
      default -> ".jpg";
    };
    return base + ext;
  }
}
