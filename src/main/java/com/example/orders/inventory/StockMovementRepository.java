package com.example.orders.inventory;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface StockMovementRepository extends JpaRepository<StockMovementEntity, Long> {

  List<StockMovementEntity> findBySkuOrderByIdDesc(String sku, Pageable pageable);

  long countBySku(String sku);
}
