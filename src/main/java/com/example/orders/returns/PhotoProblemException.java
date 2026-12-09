package com.example.orders.returns;

import org.springframework.http.HttpStatus;

/** A photo that can't be stored or shown: not a picture (400), unknown (404) or gone from the store (410). */
public class PhotoProblemException extends RuntimeException {

  private final HttpStatus status;

  public PhotoProblemException(HttpStatus status, String message) {
    super(message);
    this.status = status;
  }

  public HttpStatus getStatus() {
    return status;
  }
}
