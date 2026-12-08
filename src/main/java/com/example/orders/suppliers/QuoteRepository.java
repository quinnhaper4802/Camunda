package com.example.orders.suppliers;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface QuoteRepository extends JpaRepository<QuoteEntity, Long> {

  Optional<QuoteEntity> findByRfqIdAndSupplier(String rfqId, String supplier);

  List<QuoteEntity> findByRfqIdOrderByIdAsc(String rfqId);

  List<QuoteEntity> findByRfqIdIn(Collection<String> rfqIds);
}
