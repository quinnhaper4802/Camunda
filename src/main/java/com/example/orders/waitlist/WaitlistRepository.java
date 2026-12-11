package com.example.orders.waitlist;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface WaitlistRepository extends JpaRepository<WaitlistEntryEntity, String> {

  boolean existsBySkuAndCustomerEmailIgnoreCaseAndStatus(String sku, String customerEmail, String status);

  /** Waiting, started in Camunda and not yet told that the product is back. */
  List<WaitlistEntryEntity> findByStatusAndBackInStockAtIsNullAndProcessInstanceKeyIsNotNullOrderByCreatedAtAsc(String status);

  List<WaitlistEntryEntity> findAllByOrderByCreatedAtDesc(Pageable page);

  List<WaitlistEntryEntity> findBySkuOrderByCreatedAtDesc(String sku, Pageable page);

  List<WaitlistEntryEntity> findByStatusOrderByCreatedAtDesc(String status, Pageable page);

  List<WaitlistEntryEntity> findBySkuAndStatusOrderByCreatedAtDesc(String sku, String status, Pageable page);

  @Query("select e.sku, count(e) from WaitlistEntryEntity e where e.status = 'WAITING' group by e.sku order by count(e) desc, e.sku")
  List<Object[]> waitingPerSku();
}
