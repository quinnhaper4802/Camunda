package com.example.orders.stockcount;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface StockCountLineRepository extends JpaRepository<StockCountLineEntity, Long> {

  List<StockCountLineEntity> findByCountIdOrderBySkuAsc(String countId);

  Optional<StockCountLineEntity> findByCountIdAndSku(String countId, String sku);

  List<StockCountLineEntity> findByCountIdIn(List<String> countIds);
}
