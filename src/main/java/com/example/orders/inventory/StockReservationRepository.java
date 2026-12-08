package com.example.orders.inventory;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface StockReservationRepository extends JpaRepository<StockReservationEntity, Long> {

  Optional<StockReservationEntity> findByOrderIdAndLineNo(String orderId, int lineNo);

  List<StockReservationEntity> findByOrderIdOrderByLineNoAsc(String orderId);

  List<StockReservationEntity> findByOrderIdAndStatus(String orderId, StockReservationEntity.Status status);

  @Query("select distinct r.orderId from StockReservationEntity r where r.sku = :sku and r.status = :status")
  List<String> findOrderIdsBySkuAndStatus(@org.springframework.data.repository.query.Param("sku") String sku,
      @org.springframework.data.repository.query.Param("status") StockReservationEntity.Status status);

  /** Units currently held for running orders, per SKU: rows of [sku, sum(quantity)]. */
  @Query("select r.sku, sum(r.quantity) from StockReservationEntity r "
      + "where r.status = com.example.orders.inventory.StockReservationEntity.Status.RESERVED group by r.sku")
  List<Object[]> sumReservedBySku();
}
