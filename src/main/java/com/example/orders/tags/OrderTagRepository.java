package com.example.orders.tags;

import com.example.orders.order.OrderEntity;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderTagRepository extends JpaRepository<OrderTagEntity, String> {

  List<OrderTagEntity> findByOrderIdOrderByTag(String orderId);

  List<OrderTagEntity> findByOrderIdInOrderByTag(Collection<String> orderIds);

  /** Rows of [tag, number of orders], the most used first. */
  @Query("select t.tag, count(t) from OrderTagEntity t group by t.tag order by count(t) desc, t.tag")
  List<Object[]> countByTag();

  @Query("select o from OrderEntity o where o.orderId in (select t.orderId from OrderTagEntity t where t.tag = :tag) "
      + "order by o.createdAt desc")
  List<OrderEntity> ordersWith(@Param("tag") String tag, Pageable page);
}
