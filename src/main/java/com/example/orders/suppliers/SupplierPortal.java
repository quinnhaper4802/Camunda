package com.example.orders.suppliers;

import com.example.orders.suppliers.QuoteService.Answer;
import io.camunda.client.CamundaClient;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Where suppliers answer a request for quotes (POST /quotes/{rfqId}/{supplier}, or the simulator).
 * The answer is stored, then the message "QuoteReceived" tells the waiting instance of the
 * multi-instance subprocess in restock-process. Correlation key: "rfqId:supplier", so each
 * supplier's answer reaches exactly that supplier's instance.
 */
@Component
public class SupplierPortal {

  public static final String QUOTE_RECEIVED_MESSAGE = "QuoteReceived";

  private final QuoteService quotes;
  private final CamundaClient camunda;

  public SupplierPortal(QuoteService quotes, CamundaClient camunda) {
    this.quotes = quotes;
    this.camunda = camunda;
  }

  public Answer answer(String rfqId, String supplier, BigDecimal unitPrice, Duration leadTime) {
    Answer answer = quotes.answer(rfqId, supplier, unitPrice, leadTime);
    if (answer.onTime()) {
      camunda.newPublishMessageCommand()
          .messageName(QUOTE_RECEIVED_MESSAGE)
          .correlationKey(rfqId + ":" + Supplier.byId(supplier).map(Supplier::id).orElse(supplier))
          // Buffered briefly, in case the answer is faster than the instance reaching the catch event
          .timeToLive(Duration.ofMinutes(5))
          .variables(Map.of())
          .send()
          .join();
    }
    return answer;
  }
}
