package com.example.orders.stockreport;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface StockReportRepository extends JpaRepository<StockReportEntity, String> {

  List<StockReportEntity> findTop10ByOrderByCreatedAtDesc();

  List<StockReportEntity> findAllByOrderByCreatedAtDesc();

  /** The report a process instance wrote (a retried job must not write a second one). */
  Optional<StockReportEntity> findFirstByProcessInstanceKey(Long processInstanceKey);
}
