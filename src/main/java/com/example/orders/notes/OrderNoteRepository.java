package com.example.orders.notes;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderNoteRepository extends JpaRepository<OrderNoteEntity, String> {

  List<OrderNoteEntity> findByOrderIdOrderByCreatedAtDesc(String orderId);

  long countByOrderId(String orderId);

  /** Rows of [order id, number of notes]; orders without notes are missing. */
  @Query("select n.orderId, count(n) from OrderNoteEntity n where n.orderId in :orderIds group by n.orderId")
  List<Object[]> countByOrders(@Param("orderIds") Collection<String> orderIds);
}
