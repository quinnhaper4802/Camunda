package com.example.orders.stockcount;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StockCountRepository extends JpaRepository<StockCountEntity, String> {

  List<StockCountEntity> findAllByOrderByCreatedAtDesc(Pageable page);

  @Query("select c.countId from StockCountEntity c where c.processInstanceKey = :key")
  Optional<String> findCountIdByProcessInstanceKey(@Param("key") Long key);
}
