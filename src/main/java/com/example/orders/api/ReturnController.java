package com.example.orders.api;

import com.example.orders.order.OrderEntity;
import com.example.orders.order.OrderService;
import com.example.orders.process.ReturnProcessService;
import com.example.orders.returns.ReturnEntity;
import com.example.orders.returns.ReturnService;
import com.example.orders.returns.ReturnStatus;
import com.example.orders.returns.ReturnView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST API for returns (starts and drives return-process).
 *
 * <ul>
 *   <li>POST /orders/{orderId}/returns: the customer requests a return (within the window)</li>
 *   <li>GET /returns: latest returns</li>
 *   <li>GET /returns/{id}: return record and live process status</li>
 *   <li>POST /returns/{id}/item-received: the parcel arrived at the warehouse (message)</li>
 *   <li>POST /returns/{id}/inspection: the warehouse's inspection result (completes the user task)</li>
 *   <li>GET/POST /returns/{id}/photos, GET/DELETE /returns/{id}/photos/{photoId}: the customer's
 *       photos, kept in Camunda's document store</li>
 * </ul>
 */
@Validated
@RestController
public class ReturnController {

  /** Body of POST /orders/{orderId}/returns. */
  public record ReturnRequest(
      @NotNull @Pattern(regexp = "CHANGED_MIND|DAMAGED|WRONG_ITEM|NOT_AS_DESCRIBED|OTHER",
          message = "must be CHANGED_MIND, DAMAGED, WRONG_ITEM, NOT_AS_DESCRIBED or OTHER") String reason,
      @Size(max = 500) String comment) {}

  /** Body of POST /returns/{id}/inspection. */
  public record InspectionRequest(
      @NotNull Boolean accepted,
      @NotNull @Pattern(regexp = "AS_NEW|USED|DAMAGED", message = "must be AS_NEW, USED or DAMAGED") String condition,
      @Size(max = 500) String note) {}

  private final ReturnService returns;
  private final ReturnProcessService process;
  private final OrderService orders;
  private final com.example.orders.returns.ReturnPhotoService photos;

  public ReturnController(ReturnService returns, ReturnProcessService process, OrderService orders,
      com.example.orders.returns.ReturnPhotoService photos) {
    this.returns = returns;
    this.process = process;
    this.orders = orders;
    this.photos = photos;
  }

  @PostMapping("/orders/{orderId}/returns")
  public ResponseEntity<ReturnView> requestReturn(
      @PathVariable String orderId, @Valid @RequestBody ReturnRequest request) {
    ReturnEntity ret = returns.open(orderId, request.reason(), blankToNull(request.comment()));
    OrderEntity order = orders.get(orderId);
    long processInstanceKey = process.start(ret, order);
    returns.attachProcess(ret.getReturnId(), processInstanceKey);
    return ResponseEntity.created(URI.create("/returns/" + ret.getReturnId()))
        .body(ReturnView.of(returns.get(ret.getReturnId())));
  }

  @GetMapping("/returns")
  public List<ReturnView> latestReturns(@RequestParam(defaultValue = "20") @Min(1) @Max(200) int limit) {
    return returns.latest(limit).stream().map(ReturnView::of).toList();
  }

  @GetMapping("/returns/{returnId}")
  public Map<String, Object> getReturn(@PathVariable String returnId) {
    ReturnEntity ret = returns.get(returnId);
    return Map.of("return", ReturnView.of(ret), "process", process.status(ret.getProcessInstanceKey()),
        "photos", photos.list(returnId));
  }

  @GetMapping("/returns/{returnId}/photos")
  public List<com.example.orders.returns.ReturnPhotoService.PhotoView> listPhotos(@PathVariable String returnId) {
    return photos.list(returnId);
  }

  /** Multipart upload, field "file": JPEG, PNG, GIF or WebP up to 5 MB, at most 5 per return. */
  @PostMapping(path = "/returns/{returnId}/photos", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<com.example.orders.returns.ReturnPhotoService.PhotoView> addPhoto(
      @PathVariable String returnId,
      @org.springframework.web.bind.annotation.RequestParam("file") org.springframework.web.multipart.MultipartFile file)
      throws java.io.IOException {
    var photo = photos.add(returnId, file.getOriginalFilename(), file.getBytes());
    return ResponseEntity.created(URI.create(photo.url())).body(photo);
  }

  @GetMapping("/returns/{returnId}/photos/{photoId}")
  public ResponseEntity<byte[]> photo(@PathVariable String returnId, @PathVariable String photoId) {
    var content = photos.content(returnId, photoId);
    return ResponseEntity.ok()
        .contentType(org.springframework.http.MediaType.parseMediaType(content.contentType()))
        .header("X-Content-Type-Options", "nosniff")
        .header("Content-Disposition", org.springframework.http.ContentDisposition.inline()
            .filename(content.fileName()).build().toString())
        .cacheControl(org.springframework.http.CacheControl.maxAge(java.time.Duration.ofHours(1)).cachePrivate())
        .body(content.bytes());
  }

  @org.springframework.web.bind.annotation.DeleteMapping("/returns/{returnId}/photos/{photoId}")
  public ResponseEntity<Void> deletePhoto(@PathVariable String returnId, @PathVariable String photoId) {
    photos.delete(returnId, photoId);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/returns/{returnId}/item-received")
  public ResponseEntity<Map<String, Object>> itemReceived(@PathVariable String returnId) {
    returns.requireStatus(returnId, ReturnStatus.AWAITING_ITEM, "receive the item of");
    long messageKey = process.itemReceived(returnId);
    returns.markItemReceived(returnId);
    return ResponseEntity.accepted().body(Map.of("returnId", returnId, "messageKey", messageKey));
  }

  @PostMapping("/returns/{returnId}/inspection")
  public ResponseEntity<Map<String, Object>> inspect(
      @PathVariable String returnId, @Valid @RequestBody InspectionRequest inspection) {
    ReturnEntity ret = returns.requireStatus(returnId, ReturnStatus.INSPECTING, "inspect");
    process.inspect(ret.getProcessInstanceKey(), inspection.accepted(), inspection.condition(),
        blankToNull(inspection.note()));
    return ResponseEntity.accepted().body(Map.of("returnId", returnId, "accepted", inspection.accepted()));
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }
}
