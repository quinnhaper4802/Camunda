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
  long countByStatusIn(java.util.Collection<OrderStatus> statuses);

  long countByStatusInAndUpdatedAtAfter(java.util.Collection<OrderStatus> statuses, java.time.Instant after);

  List<OrderEntity> findByProcessInstanceKeyIn(java.util.Collection<Long> keys);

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

  /** The filter of the order export; {@code like} is a lower-case pattern with {@code !} as escape character. */
  String EXPORT_FILTER = " from OrderEntity o where o.status in :statuses "
      + "and o.createdAt >= :from and o.createdAt < :to "
      + "and (:backorder = false or o.backorderSkus is not null) "
      + "and (lower(o.orderId) like :like escape '!' or lower(o.customerEmail) like :like escape '!' "
      + "or lower(o.source) like :like escape '!' or o.status in :statusesFound)";

  @Query("select o" + EXPORT_FILTER + " order by o.createdAt desc, o.orderId")
  java.util.stream.Stream<OrderEntity> streamForExport(@Param("statuses") java.util.Collection<OrderStatus> statuses,
      @Param("from") java.time.Instant from, @Param("to") java.time.Instant to,
      @Param("backorder") boolean backorder, @Param("like") String like,
      @Param("statusesFound") java.util.Collection<OrderStatus> statusesFound);

  @Query("select count(o)" + EXPORT_FILTER)
  long countForExport(@Param("statuses") java.util.Collection<OrderStatus> statuses,
      @Param("from") java.time.Instant from, @Param("to") java.time.Instant to,
      @Param("backorder") boolean backorder, @Param("like") String like,
      @Param("statusesFound") java.util.Collection<OrderStatus> statusesFound);

  /** Reads an order and locks its row until the transaction ends (SELECT ... FOR UPDATE). */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select o from OrderEntity o where o.orderId = :orderId")
  Optional<OrderEntity> findForUpdate(@Param("orderId") String orderId);

  /** Rows of [customer (lower case), orders, paid in completed orders, orders in progress, latest order at]. */
  @Query("select lower(o.customerEmail), count(o), "
      + "sum(case when o.status = com.example.orders.order.OrderStatus.COMPLETED then coalesce(o.total, o.amount) else 0 end), "
      + "sum(case when o.status in :finished then 0 else 1 end), max(o.createdAt) "
      + "from OrderEntity o where lower(o.customerEmail) like :like escape '!' "
      + "group by lower(o.customerEmail) order by max(o.createdAt) desc")
  List<Object[]> customers(@Param("like") String like,
      @Param("finished") java.util.Collection<OrderStatus> finished, Pageable pageable);

  /** Rows of [status, number of orders, sum of what they pay] of one customer (lower case). */
  @Query("select o.status, count(o), sum(coalesce(o.total, o.amount)) from OrderEntity o "
      + "where lower(o.customerEmail) = :email group by o.status")
  List<Object[]> countAndSumByStatusOf(@Param("email") String email);

  @Query("select o from OrderEntity o where lower(o.customerEmail) = :email order by o.createdAt desc")
  List<OrderEntity> ofCustomer(@Param("email") String email, Pageable pageable);

  @Query("select o from OrderEntity o where lower(o.customerEmail) = :email and o.status not in :finished "
      + "order by o.createdAt desc")
  List<OrderEntity> runningOfCustomer(@Param("email") String email,
      @Param("finished") java.util.Collection<OrderStatus> finished, Pageable pageable);
}
