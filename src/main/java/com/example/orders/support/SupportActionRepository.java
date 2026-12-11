package com.example.orders.support;

import java.math.BigDecimal;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SupportActionRepository extends JpaRepository<SupportActionEntity, String> {

  List<SupportActionEntity> findByCaseIdOrderByCreatedAtAsc(String caseId);

  /** The case of a step, without loading the step itself (see SupportCaseService.lockCaseOf). */
  @Query("select a.caseId from SupportActionEntity a where a.actionId = :actionId")
  java.util.Optional<String> caseIdOf(@Param("actionId") String actionId);

  /** What support cases refunded on an order so far (all its cases). */
  @Query("select coalesce(sum(a.amount), 0) from SupportActionEntity a "
      + "where a.orderId = :orderId and a.kind = 'REFUND' and a.status = 'DONE'")
  BigDecimal refundedForOrder(@Param("orderId") String orderId);

  /** The refunds support cases paid out on an order, the first one first. */
  @Query("select a from SupportActionEntity a "
      + "where a.orderId = :orderId and a.kind = 'REFUND' and a.status = 'DONE' order by a.createdAt")
  List<SupportActionEntity> refundsOf(@Param("orderId") String orderId);
}
