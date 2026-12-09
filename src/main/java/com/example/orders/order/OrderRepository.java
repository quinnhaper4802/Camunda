package com.example.orders.order;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<OrderEntity, String> {

  List<OrderEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);

  List<OrderEntity> findByOrderIdStartingWithOrderByCreatedAtAsc(String prefix);

  /** The order a process instance belongs to (e.g. to log a migration against it). */
  @Query("select o.orderId from OrderEntity o where o.processInstanceKey = :key")
  java.util.Optional<String> findOrderIdByProcessInstanceKey(@Param("key") Long key);

  /** Rows of [status, number of orders, sum of what they pay (total after discounts, else amount)]. */
  @Query("select o.status, count(o), sum(coalesce(o.total, o.amount)) from OrderEntity o group by o.status")
  List<Object[]> countAndSumByStatus();

  @Query("select o.orderId from OrderEntity o where o.recalledSku = :sku order by o.createdAt")
  List<String> findOrderIdsStoppedByRecall(@Param("sku") String sku);

  /** Orders on back-order for this SKU that are still running, oldest first. */
  @Query("select o.orderId from OrderEntity o where o.backorderSkus like concat('%,', :sku, ',%') "
      + "and o.status not in :finished order by o.createdAt")
  List<String> findOrderIdsWaitingFor(@Param("sku") String sku,
      @Param("finished") java.util.Collection<OrderStatus> finished);

  /** Orders from this address (any case) created after the given time, except this one. */
  long countByCustomerEmailIgnoreCaseAndCreatedAtAfterAndOrderIdNot(String customerEmail,
      java.time.Instant createdAt, String orderId);

  /** How many other addresses already paid with this gift card. */
  @Query("select count(distinct lower(o.customerEmail)) from OrderEntity o "
      + "where o.giftCardCode = :code and lower(o.customerEmail) <> lower(:email)")
  long countOtherGiftCardCustomers(@Param("code") String code, @Param("email") String email);

  /** Reads an order and locks its row until the transaction ends (SELECT ... FOR UPDATE). */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select o from OrderEntity o where o.orderId = :orderId")
  Optional<OrderEntity> findForUpdate(@Param("orderId") String orderId);
}
