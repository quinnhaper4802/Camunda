package com.example.orders.support;

public class SupportCaseNotFoundException extends RuntimeException {
  public SupportCaseNotFoundException(String caseId) {
    super("Support case " + caseId + " does not exist");
  }
}
